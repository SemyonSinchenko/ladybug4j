package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.UnionMode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * Builds spill batches of every physical form spill files use, column by column, into governed
 * native buffers: fixed widths, Booleans as bits and as bytes, 16-byte values, strings, internal
 * IDs, lists, fixed-size lists, structs, maps and dense unions, with nulls. Every buffer starts
 * {@code skew} bytes into its allocation, so writers see misaligned, sliced segments.
 */
final class SpillColumns {

  private static final ValueLayout.OfLong LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfInt INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final int skew;
  private final List<ScratchBuffers.Allocation> allocations = new ArrayList<>();
  final List<Field> fields = new ArrayList<>();
  final List<SpillBatch.FieldNode> nodes = new ArrayList<>();
  final List<MemorySegment> buffers = new ArrayList<>();

  SpillColumns(MemoryGovernor governor, MemoryScope scope, int skew) {
    this.governor = governor;
    this.scope = scope;
    this.skew = skew;
  }

  Schema schema() {
    return new Schema(fields);
  }

  SpillBatch batch(long rows) {
    return new SpillBatch(rows, nodes, buffers);
  }

  /** Closes every buffer. */
  void close() {
    for (ScratchBuffers.Allocation allocation : allocations) {
      allocation.lease().close();
      allocation.owner().close();
    }
    allocations.clear();
  }

  static Field field(String name, ArrowType type, String logicalType, Field... children) {
    return new Field(
        name,
        new FieldType(true, type, null, Map.of("ladybug4j.logicalType", logicalType)),
        List.of(children));
  }

  MemorySegment segment(long bytes) {
    ScratchBuffers.Allocation allocation =
        ScratchBuffers.allocate(bytes + skew + 8, governor, scope);
    allocations.add(allocation);
    return allocation.segment().asSlice(skew, bytes);
  }

  /** A validity bitmap of {@code nulls}, or an empty segment without nulls. */
  MemorySegment validity(boolean[] nulls) {
    int count = 0;
    for (boolean isNull : nulls) {
      count += isNull ? 1 : 0;
    }
    if (count == 0) {
      return MemorySegment.ofArray(new byte[0]);
    }
    MemorySegment bits = segment((nulls.length + 7) / 8);
    for (int i = 0; i < nulls.length; i++) {
      if (!nulls[i]) {
        bits.set(
            ValueLayout.JAVA_BYTE,
            i / 8,
            (byte) (bits.get(ValueLayout.JAVA_BYTE, i / 8) | (1 << (i % 8))));
      }
    }
    return bits;
  }

  private void node(long length, boolean[] nulls) {
    int count = 0;
    for (boolean isNull : nulls) {
      count += isNull ? 1 : 0;
    }
    nodes.add(new SpillBatch.FieldNode(length, count));
  }

  /**
   * A fixed-width column of {@code width} bytes per value, value {@code i} filled from {@code
   * values[i]}.
   */
  void fixed(Field field, int width, long[] values, boolean[] nulls) {
    fields.add(field);
    addFixed(width, values, nulls);
  }

  private void addFixed(int width, long[] values, boolean[] nulls) {
    node(values.length, nulls);
    buffers.add(validity(nulls));
    MemorySegment data = segment((long) values.length * width);
    for (int i = 0; i < values.length; i++) {
      for (int b = 0; b < width; b++) {
        data.set(
            ValueLayout.JAVA_BYTE, (long) i * width + b, (byte) (values[i] >>> ((b % 8) * 8) ^ b));
      }
    }
    buffers.add(data);
  }

  void bits(String name, boolean[] values, boolean[] nulls) {
    fields.add(field(name, ArrowType.Bool.INSTANCE, "BOOL"));
    node(values.length, nulls);
    buffers.add(validity(nulls));
    MemorySegment data = segment((values.length + 7) / 8);
    for (int i = 0; i < values.length; i++) {
      if (values[i]) {
        data.set(
            ValueLayout.JAVA_BYTE,
            i / 8,
            (byte) (data.get(ValueLayout.JAVA_BYTE, i / 8) | (1 << (i % 8))));
      }
    }
    buffers.add(data);
  }

  void largeUtf8(String name, String[] values) {
    fields.add(field(name, ArrowType.LargeUtf8.INSTANCE, "STRING"));
    boolean[] nulls = new boolean[values.length];
    for (int i = 0; i < values.length; i++) {
      nulls[i] = values[i] == null;
    }
    node(values.length, nulls);
    buffers.add(validity(nulls));
    MemorySegment offsets = segment((values.length + 1L) * 8);
    List<byte[]> bytes = new ArrayList<>();
    long end = 0;
    for (int i = 0; i < values.length; i++) {
      byte[] b = values[i] == null ? new byte[0] : values[i].getBytes(StandardCharsets.UTF_8);
      bytes.add(b);
      offsets.set(LONG, (long) i * 8, end);
      end += b.length;
    }
    offsets.set(LONG, (long) values.length * 8, end);
    MemorySegment data = segment(end);
    long at = 0;
    for (byte[] b : bytes) {
      MemorySegment.copy(MemorySegment.ofArray(b), 0, data, at, b.length);
      at += b.length;
    }
    buffers.add(offsets);
    buffers.add(data);
  }

  /** An internal ID: a struct of its node offsets and table IDs. */
  void internalId(String name, long[] offsets, long[] tables, boolean[] nulls) {
    fields.add(
        field(
            name,
            ArrowType.Struct.INSTANCE,
            "INTERNAL_ID",
            field("offset", new ArrowType.Int(64, true), "INT64"),
            field("table", new ArrowType.Int(64, true), "INT64")));
    node(offsets.length, nulls);
    buffers.add(validity(nulls));
    addLongs(offsets);
    addLongs(tables);
  }

  private void addLongs(long[] values) {
    nodes.add(new SpillBatch.FieldNode(values.length, 0));
    buffers.add(MemorySegment.ofArray(new byte[0]));
    MemorySegment data = segment((long) values.length * 8);
    for (int i = 0; i < values.length; i++) {
      data.set(LONG, (long) i * 8, values[i]);
    }
    buffers.add(data);
  }

  /** A list of INT32 lists with int32 offsets; {@code null} entries are null lists. */
  void list(String name, int[][] lists) {
    fields.add(
        field(
            name,
            ArrowType.List.INSTANCE,
            "LIST",
            field("item", new ArrowType.Int(32, true), "INT32")));
    boolean[] nulls = new boolean[lists.length];
    for (int i = 0; i < lists.length; i++) {
      nulls[i] = lists[i] == null;
    }
    node(lists.length, nulls);
    buffers.add(validity(nulls));
    MemorySegment offsets = segment((lists.length + 1L) * 4);
    int end = 0;
    List<Integer> flat = new ArrayList<>();
    for (int i = 0; i < lists.length; i++) {
      offsets.set(INT, (long) i * 4, end);
      if (lists[i] != null) {
        for (int v : lists[i]) {
          flat.add(v);
        }
        end += lists[i].length;
      }
    }
    offsets.set(INT, (long) lists.length * 4, end);
    buffers.add(offsets);
    nodes.add(new SpillBatch.FieldNode(end, 0));
    buffers.add(MemorySegment.ofArray(new byte[0]));
    MemorySegment data = segment(end * 4L);
    for (int i = 0; i < end; i++) {
      data.set(INT, i * 4L, flat.get(i));
    }
    buffers.add(data);
  }

  /** A fixed-size list of {@code size} INT64 values per entry, all valid. */
  void fixedList(String name, int size, long[] flat) {
    fields.add(
        field(
            name,
            new ArrowType.FixedSizeList(size),
            "ARRAY",
            field("item", new ArrowType.Int(64, true), "INT64")));
    int length = flat.length / size;
    nodes.add(new SpillBatch.FieldNode(length, 0));
    buffers.add(MemorySegment.ofArray(new byte[0]));
    addLongs(flat);
  }

  /** A struct of an INT64 child and a 16-byte child, with nulls at the struct level. */
  void struct(String name, long[] values, boolean[] nulls) {
    fields.add(
        field(
            name,
            ArrowType.Struct.INSTANCE,
            "STRUCT",
            field("a", new ArrowType.Int(64, true), "INT64"),
            field("b", new ArrowType.FixedSizeBinary(16), "INTERVAL")));
    node(values.length, nulls);
    buffers.add(validity(nulls));
    addLongs(values);
    addFixed(16, values, new boolean[values.length]);
  }

  /** A map of INT64 keys to DOUBLE values: offsets and a struct of entries. */
  void map(String name, int[] counts) {
    Field entries =
        new Field(
            "entries",
            FieldType.notNullable(ArrowType.Struct.INSTANCE),
            List.of(
                new Field("key", FieldType.notNullable(new ArrowType.Int(64, true)), List.of()),
                field(
                    "value",
                    new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE),
                    "DOUBLE")));
    fields.add(
        new Field(
            name,
            new FieldType(
                true, new ArrowType.Map(false), null, Map.of("ladybug4j.logicalType", "MAP")),
            List.of(entries)));
    node(counts.length, new boolean[counts.length]);
    buffers.add(MemorySegment.ofArray(new byte[0]));
    MemorySegment offsets = segment((counts.length + 1L) * 4);
    int end = 0;
    for (int i = 0; i < counts.length; i++) {
      offsets.set(INT, (long) i * 4, end);
      end += counts[i];
    }
    offsets.set(INT, (long) counts.length * 4, end);
    buffers.add(offsets);
    nodes.add(new SpillBatch.FieldNode(end, 0));
    buffers.add(MemorySegment.ofArray(new byte[0]));
    long[] keys = new long[end];
    for (int i = 0; i < end; i++) {
      keys[i] = i * 3L;
    }
    addLongs(keys);
    addFixed(8, keys, new boolean[end]);
  }

  /** A dense union of an INT64 member and a STRING member; even rows pick the first. */
  void denseUnion(String name, int rows) {
    fields.add(
        new Field(
            name,
            new FieldType(
                true,
                new ArrowType.Union(UnionMode.Dense, new int[] {0, 1}),
                null,
                Map.of("ladybug4j.logicalType", "UNION")),
            List.of(
                field("i", new ArrowType.Int(64, true), "INT64"),
                field("s", ArrowType.LargeUtf8.INSTANCE, "STRING"))));
    nodes.add(new SpillBatch.FieldNode(rows, 0));
    MemorySegment types = segment(rows);
    MemorySegment offsets = segment(rows * 4L);
    int even = 0;
    int odd = 0;
    for (int i = 0; i < rows; i++) {
      boolean first = i % 2 == 0;
      types.set(ValueLayout.JAVA_BYTE, i, (byte) (first ? 0 : 1));
      offsets.set(INT, i * 4L, first ? even++ : odd++);
    }
    buffers.add(types);
    buffers.add(offsets);
    long[] longs = new long[even];
    for (int i = 0; i < even; i++) {
      longs[i] = -i;
    }
    addLongs(longs);
    String[] strings = new String[odd];
    for (int i = 0; i < odd; i++) {
      strings[i] = "member " + i;
    }
    // The STRING member's field was added with the union; only its node and buffers follow.
    List<Field> saved = new ArrayList<>(fields);
    largeUtf8("ignored", strings);
    fields.clear();
    fields.addAll(saved);
  }
}
