package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.arrow.vector.types.UnionMode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;

/**
 * Spill forms of canonical, base-zero value trees (change 138, design D3): the Arrow field of a
 * {@link VectorLayout}, the field nodes and buffers of a tree's rows taken from its own segments,
 * and the restore of a tree from a read-back batch into adopted spillable owners.
 *
 * <p>Arrow forms, buffer for buffer: fixed widths of 1, 2, 4 and 8 bytes as signed integers and
 * other widths as fixed-size binaries; Booleans as bit-packed {@code bool}; UTF-8 with int32
 * offsets; an internal ID as a struct of non-null {@code int64} children {@code table} and {@code
 * offset}; lists, fixed-size lists and structs as themselves; a dense union, which always carries a
 * validity bitmap in the engine and none in Arrow, as a struct holding that validity whose one
 * child is the union with type IDs {@code 0..n-1}. A non-nullable node writes an empty validity
 * buffer.
 *
 * <p>Writing clears each node's validity bits past its length in place: they belong to no row, and
 * read-back validation requires them to be zero.
 */
public final class SpillVectors {

  /** The field metadata key holding a field's execution layout. */
  public static final String LAYOUT_KEY = "ladybug4j.layout";

  private static final ValueLayout.OfInt LE_INT = NativeLayouts.LE_INT;
  private static final MemorySegment EMPTY = MemorySegment.NULL;

  private SpillVectors() {}

  /** The Arrow field of a tree of {@code layout}, named {@code name}, its layout in metadata. */
  static Field field(String name, VectorLayout layout) {
    Field field = node(name, layout);
    return new Field(
        name,
        new FieldType(
            field.isNullable(), field.getType(), null, Map.of(LAYOUT_KEY, layout.toString())),
        field.getChildren());
  }

  private static Field node(String name, VectorLayout layout) {
    boolean nullable = layout.nullable();
    return switch (layout.form()) {
      case FIXED_WIDTH -> leaf(name, nullable, fixedType(layout.byteWidth()));
      case BOOLEAN -> leaf(name, nullable, ArrowType.Bool.INSTANCE);
      case UTF8 -> leaf(name, nullable, ArrowType.Utf8.INSTANCE);
      case INTERNAL_ID -> internalIdField(name, nullable);
      case LIST ->
          new Field(
              name,
              new FieldType(nullable, ArrowType.List.INSTANCE, null),
              List.of(node("item", layout.child(0))));
      case FIXED_LIST ->
          new Field(
              name,
              new FieldType(nullable, new ArrowType.FixedSizeList(layout.listSize()), null),
              List.of(node("item", layout.child(0))));
      case STRUCT -> {
        List<Field> children = new ArrayList<>();
        for (int c = 0; c < layout.childCount(); c++) {
          children.add(node(layout.names().get(c), layout.child(c)));
        }
        yield new Field(name, new FieldType(nullable, ArrowType.Struct.INSTANCE, null), children);
      }
      case DENSE_UNION -> {
        List<Field> members = new ArrayList<>();
        int[] typeIds = new int[layout.childCount()];
        for (int c = 0; c < layout.childCount(); c++) {
          members.add(node(layout.names().get(c), layout.child(c)));
          typeIds[c] = c;
        }
        Field union =
            new Field(
                "union",
                new FieldType(false, new ArrowType.Union(UnionMode.Dense, typeIds), null),
                members);
        yield new Field(name, new FieldType(true, ArrowType.Struct.INSTANCE, null), List.of(union));
      }
      case UNSUPPORTED -> throw new IllegalArgumentException("unsupported layout " + layout);
    };
  }

  /** The Arrow type of a fixed width: a signed integer of 1, 2, 4 or 8 bytes, else binary. */
  static ArrowType fixedType(int width) {
    return switch (width) {
      case 1, 2, 4, 8 -> new ArrowType.Int(8 * width, true);
      default -> new ArrowType.FixedSizeBinary(width);
    };
  }

  /** The Arrow field of an internal ID: a struct of {@code table} and {@code offset}. */
  static Field internalIdField(String name, boolean nullable) {
    return new Field(
        name,
        new FieldType(nullable, ArrowType.Struct.INSTANCE, null),
        List.of(
            leaf("table", false, new ArrowType.Int(64, true)),
            leaf("offset", false, new ArrowType.Int(64, true))));
  }

  private static Field leaf(String name, boolean nullable, ArrowType type) {
    return new Field(name, new FieldType(nullable, type, null), List.of());
  }

  /**
   * Appends the field nodes and buffers of rows {@code [0, rows)} of {@code store}, a canonical
   * child-domain tree of {@code layout}, in Arrow preorder. The buffers are slices of the store's
   * own segments.
   *
   * @throws IllegalStateException if a node is not at base zero
   */
  public static void describe(
      ValueVector store,
      VectorLayout layout,
      int rows,
      List<SpillBatch.FieldNode> nodes,
      List<MemorySegment> buffers) {
    describe(store.storeView(), layout, rows, nodes, buffers);
  }

  private static void describe(
      VectorView view,
      VectorLayout layout,
      long length,
      List<SpillBatch.FieldNode> nodes,
      List<MemorySegment> buffers) {
    if (view.base() != 0) {
      throw new IllegalStateException("a spilled tree must start at base zero: " + view.base());
    }
    if (layout.form() == VectorLayout.Form.DENSE_UNION) {
      nodes.add(new SpillBatch.FieldNode(length, validity(view, layout, length, buffers)));
      nodes.add(new SpillBatch.FieldNode(length, 0));
      buffers.add(view.data().asSlice(0, length));
      buffers.add(view.offsets().asSlice(0, length * 4));
      for (int c = 0; c < layout.childCount(); c++) {
        VectorView member = view.child(c);
        describe(member, layout.child(c), member.count(), nodes, buffers);
      }
      return;
    }
    int at = nodes.size();
    nodes.add(null);
    long nulls = validity(view, layout, length, buffers);
    nodes.set(at, new SpillBatch.FieldNode(length, nulls));
    switch (layout.form()) {
      case FIXED_WIDTH ->
          buffers.add(
              view.data().asSlice(0, MemorySizes.checkedMultiply(length, layout.byteWidth())));
      case BOOLEAN -> buffers.add(view.data().asSlice(0, (length + 7) >>> 3));
      case UTF8 -> {
        MemorySegment offsets = view.offsets().asSlice(0, (length + 1) * 4);
        buffers.add(offsets);
        buffers.add(view.data().asSlice(0, offsets.get(LE_INT, length * 4)));
      }
      case INTERNAL_ID -> {
        nodes.add(new SpillBatch.FieldNode(length, 0));
        buffers.add(EMPTY);
        buffers.add(view.tableIds().asSlice(0, length * 8));
        nodes.add(new SpillBatch.FieldNode(length, 0));
        buffers.add(EMPTY);
        buffers.add(view.idOffsets().asSlice(0, length * 8));
      }
      case LIST -> {
        MemorySegment offsets = view.offsets().asSlice(0, (length + 1) * 4);
        buffers.add(offsets);
        describe(view.child(0), layout.child(0), offsets.get(LE_INT, length * 4), nodes, buffers);
      }
      case FIXED_LIST ->
          describe(
              view.child(0),
              layout.child(0),
              MemorySizes.checkedMultiply(length, layout.listSize()),
              nodes,
              buffers);
      case STRUCT -> {
        for (int c = 0; c < layout.childCount(); c++) {
          describe(view.child(c), layout.child(c), length, nodes, buffers);
        }
      }
      case DENSE_UNION, UNSUPPORTED -> throw new IllegalStateException("unreachable " + layout);
    }
  }

  /** Adds a node's validity slot, its tail cleared, and returns its null count. */
  private static long validity(
      VectorView view, VectorLayout layout, long length, List<MemorySegment> buffers) {
    if (!layout.nullable()) {
      buffers.add(EMPTY);
      return 0;
    }
    MemorySegment bits = view.validity().asSlice(0, (length + 7) >>> 3);
    buffers.add(bits);
    return clearTailAndCountNulls(bits, length);
  }

  /**
   * Clears the bits of {@code validity} past {@code length} in its last byte and returns the number
   * of zero bits below {@code length}.
   */
  public static long clearTailAndCountNulls(MemorySegment validity, long length) {
    long bytes = (length + 7) >>> 3;
    int tail = (int) (length & 7);
    if (tail != 0) {
      byte last = validity.get(ValueLayout.JAVA_BYTE, bytes - 1);
      validity.set(ValueLayout.JAVA_BYTE, bytes - 1, (byte) (last & ((1 << tail) - 1)));
    }
    long set = 0;
    long words = bytes >>> 3;
    for (long w = 0; w < words; w++) {
      set += Long.bitCount(validity.get(NativeLayouts.LE_LONG, w << 3));
    }
    for (long b = words << 3; b < bytes; b++) {
      set += Integer.bitCount(validity.get(ValueLayout.JAVA_BYTE, b) & 0xFF);
    }
    return length - set;
  }

  /**
   * Restores a child-domain tree of {@code layout} with {@code rows} rows from the next nodes and
   * buffers of {@code cursor}, written by {@link #describe}: every buffer is copied into a
   * spillable owner leased from {@code governor} in {@code scope} and adopted, which validates the
   * tree again. The result is a parentless store at base zero with {@code rows} rows.
   *
   * @throws SpillException if the batch does not hold the tree's nodes and buffers
   */
  public static ValueVector restore(
      VectorLayout layout,
      int rows,
      BatchCursor cursor,
      MemoryGovernor governor,
      MemoryScope scope) {
    return restoreNode(layout, rows, cursor, governor, scope);
  }

  private static ValueVector restoreNode(
      VectorLayout layout,
      long length,
      BatchCursor cursor,
      MemoryGovernor governor,
      MemoryScope scope) {
    int count = Math.toIntExact(length);
    cursor.node(length);
    List<MemoryOwner> owners = new ArrayList<>(3);
    List<ValueVector> children = new ArrayList<>();
    try {
      MemoryOwner validity = null;
      if (layout.nullable()) {
        validity = copyValidity(cursor.buffer(), count, governor, scope);
      } else {
        cursor.buffer();
      }
      switch (layout.form()) {
        case FIXED_WIDTH, BOOLEAN -> owners.add(copy(cursor.buffer(), governor, scope));
        case UTF8 -> {
          owners.add(copy(cursor.buffer(), governor, scope));
          owners.add(copy(cursor.buffer(), governor, scope));
        }
        case INTERNAL_ID -> {
          cursor.node(length);
          cursor.buffer();
          owners.add(copy(cursor.buffer(), governor, scope));
          cursor.node(length);
          cursor.buffer();
          owners.add(copy(cursor.buffer(), governor, scope));
        }
        case LIST -> {
          MemorySegment offsets = cursor.buffer();
          owners.add(copy(offsets, governor, scope));
          long childLength = offsets.byteSize() == 0 ? 0 : offsets.get(LE_INT, length * 4);
          children.add(restoreNode(layout.child(0), childLength, cursor, governor, scope));
        }
        case FIXED_LIST ->
            children.add(
                restoreNode(
                    layout.child(0),
                    MemorySizes.checkedMultiply(length, layout.listSize()),
                    cursor,
                    governor,
                    scope));
        case STRUCT -> {
          for (int c = 0; c < layout.childCount(); c++) {
            children.add(restoreNode(layout.child(c), length, cursor, governor, scope));
          }
        }
        case DENSE_UNION -> {
          cursor.node(length);
          owners.add(copy(cursor.buffer(), governor, scope));
          owners.add(copy(cursor.buffer(), governor, scope));
          for (int c = 0; c < layout.childCount(); c++) {
            children.add(
                restoreNode(layout.child(c), cursor.peekLength(), cursor, governor, scope));
          }
        }
        case UNSUPPORTED -> throw new SpillException("unsupported layout " + layout);
      }
      if (validity != null) {
        owners.add(validity);
      }
      ValueVector vector = ValueVector.adoptChild(layout, count, owners, children, governor, scope);
      vector.setBaseAndCount(0, count);
      return vector;
    } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
      close(owners, children);
      throw new SpillException(
          "a spilled " + layout + " tree is malformed: " + malformed, malformed);
    } catch (RuntimeException | Error failure) {
      close(owners, children);
      throw failure;
    }
  }

  private static void close(List<MemoryOwner> owners, List<ValueVector> children) {
    for (ValueVector child : children) {
      child.closeAndReleaseStorage();
    }
    for (MemoryOwner owner : owners) {
      owner.close();
    }
  }

  /**
   * A spillable owner holding a copy of {@code source}, padded with zero bytes to whole 8-byte
   * words plus {@link Validity#PADDING_BYTES}, so word-wide readers stay inside it.
   */
  public static MemoryOwner copy(MemorySegment source, MemoryGovernor governor, MemoryScope scope) {
    long bytes = source.byteSize();
    long size = MemorySizes.checkedAdd((bytes + 7) & ~7L, Validity.PADDING_BYTES);
    ScratchBuffers.Allocation allocation = ScratchBuffers.allocateSpillable(size, governor, scope);
    try (var lease = allocation.lease()) {
      MemorySegment target = lease.segment();
      MemorySegment.copy(source, 0, target, 0, bytes);
      target.asSlice(bytes).fill((byte) 0);
    } catch (RuntimeException | Error failure) {
      allocation.owner().close();
      throw failure;
    }
    return allocation.owner();
  }

  /** {@link #copy} of a validity bitmap of {@code length} bits; an empty source means all valid. */
  public static MemoryOwner copyValidity(
      MemorySegment source, int length, MemoryGovernor governor, MemoryScope scope) {
    if (source.byteSize() != 0) {
      return copy(source, governor, scope);
    }
    long bytes = (length + 7L) >>> 3;
    ScratchBuffers.Allocation allocation =
        ScratchBuffers.allocateSpillable(
            MemorySizes.checkedAdd((bytes + 7) & ~7L, Validity.PADDING_BYTES), governor, scope);
    try (var lease = allocation.lease()) {
      MemorySegment target = lease.segment();
      target.fill((byte) 0);
      target.asSlice(0, bytes).fill((byte) -1);
      clearTailAndCountNulls(target, length);
    } catch (RuntimeException | Error failure) {
      allocation.owner().close();
      throw failure;
    }
    return allocation.owner();
  }

  /** A read position over one read-back batch's field nodes and buffers. */
  public static final class BatchCursor {

    private final String name;
    private final List<SpillBatch.FieldNode> nodes;
    private final List<MemorySegment> buffers;
    private int nextNode;
    private int nextBuffer;

    public BatchCursor(String name, SpillReader.Batch batch) {
      this(name, batch.nodes(), batch.buffers());
    }

    public BatchCursor(String name, List<SpillBatch.FieldNode> nodes, List<MemorySegment> buffers) {
      this.name = name;
      this.nodes = nodes;
      this.buffers = buffers;
    }

    /**
     * The next field node, checked to have {@code length} entries.
     *
     * @throws SpillException if there is none or its length differs
     */
    public SpillBatch.FieldNode node(long length) {
      if (nextNode >= nodes.size()) {
        throw new SpillException(name + ": the batch has too few field nodes");
      }
      SpillBatch.FieldNode node = nodes.get(nextNode++);
      if (node.length() != length) {
        throw new SpillException(
            name
                + ": field node "
                + (nextNode - 1)
                + " has "
                + node.length()
                + " entries, not "
                + length);
      }
      return node;
    }

    /** The length of the next field node, without consuming it. */
    public long peekLength() {
      if (nextNode >= nodes.size()) {
        throw new SpillException(name + ": the batch has too few field nodes");
      }
      return nodes.get(nextNode).length();
    }

    /**
     * The next buffer.
     *
     * @throws SpillException if there is none
     */
    public MemorySegment buffer() {
      if (nextBuffer >= buffers.size()) {
        throw new SpillException(name + ": the batch has too few buffers");
      }
      return buffers.get(nextBuffer++);
    }

    /** Whether every node and buffer was consumed. */
    public boolean atEnd() {
      return nextNode == nodes.size() && nextBuffer == buffers.size();
    }
  }
}
