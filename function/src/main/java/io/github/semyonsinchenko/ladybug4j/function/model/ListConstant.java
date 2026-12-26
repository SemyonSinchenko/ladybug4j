package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * An immutable list value of a query parameter: a {@code LIST} of {@code BOOL}, {@code INT64},
 * {@code DOUBLE} or {@code STRING} leaves at any nesting depth, with null elements at every level.
 * It is stored as primitive arrays per nesting level, as Arrow lays a list out, so its heap objects
 * do not grow with its length.
 *
 * <p>Level {@code k} holds the elements at nesting depth {@code k}: level 0 is the list's own
 * elements. A level above the leaves holds lists, with {@code offsets[k]} (one more entry than the
 * level has elements) indexing level {@code k + 1}; the leaf level holds scalars in {@code longs}
 * ({@code BOOL} as 0 or 1, {@code INT64}), {@code doubles}, or {@code utf8} with cumulative ends.
 *
 * <p>The type follows native {@code lbug_value_create_list}: a list's element type is the maximum
 * of its elements' types, where {@code STRING} absorbs any other type at that list and nested
 * element types join as native {@code LogicalTypeUtils::tryGetMaxLogicalType} does ({@code INT64}
 * widens to {@code DOUBLE}; an empty list or a null element adds nothing). A list whose leaf type
 * stays unknown (empty or all null) is a list of {@code STRING}, so it can be unwound and
 * materialized.
 *
 * <p>Lifetime: immutable; safe to share between threads.
 */
public final class ListConstant {

  /** Node kinds of the pre-order encoding read by {@link #fromNodes}. */
  public static final byte NULL = 0;

  public static final byte BOOL = 1;
  public static final byte INT64 = 2;
  public static final byte DOUBLE = 3;
  public static final byte STRING = 4;
  public static final byte LIST = 5;

  private final LogicalType type;
  private final LogicalTypeId leaf;
  private final int[][] offsets;
  private final boolean[][] valid;
  private final long[] longs;
  private final double[] doubles;
  private final byte[] utf8;
  private final int[] utf8Ends;

  private ListConstant(
      LogicalType type,
      int[][] offsets,
      boolean[][] valid,
      long[] longs,
      double[] doubles,
      byte[] utf8,
      int[] utf8Ends) {
    this.type = type;
    this.leaf = leafType(type).id();
    this.offsets = offsets;
    this.valid = valid;
    this.longs = longs;
    this.doubles = doubles;
    this.utf8 = utf8;
    this.utf8Ends = utf8Ends;
  }

  /**
   * The list of Java values: {@code null}, {@code Boolean}, {@code Long}, {@code Integer}, {@code
   * Short} or {@code Byte} as {@code INT64}, {@code Double} or {@code Float} as {@code DOUBLE},
   * {@code String}, and nested {@code List}s.
   *
   * @throws IllegalArgumentException for another value type or element types native cannot join
   */
  public static ListConstant of(List<?> values) {
    Nodes nodes = new Nodes();
    nodes.add(values);
    return fromNodes(
        Arrays.copyOf(nodes.kinds, nodes.count),
        Arrays.copyOf(nodes.sizes, nodes.count),
        Arrays.copyOf(nodes.longs, nodes.count),
        Arrays.copyOf(nodes.doubles, nodes.count),
        Arrays.copyOf(nodes.utf8, nodes.utf8Length),
        Arrays.copyOf(nodes.utf8Ends, nodes.count));
  }

  /**
   * The list encoded as nodes in pre-order, the form a client passes as primitives: node {@code i}
   * has kind {@code kinds[i]}; a {@link #LIST} node is followed by its {@code sizes[i]} elements; a
   * {@link #BOOL} (0 or 1) or {@link #INT64} node's value is {@code longs[i]}, a {@link #DOUBLE}
   * node's {@code doubles[i]}, and a {@link #STRING} node's the UTF-8 bytes from the previous
   * node's {@code utf8Ends} entry (0 for node 0) to its own. Node 0 is the list itself.
   *
   * @throws IllegalArgumentException for a malformed encoding, invalid UTF-8, or element types
   *     native cannot join, with native's message
   */
  public static ListConstant fromNodes(
      byte[] kinds, int[] sizes, long[] longs, double[] doubles, byte[] utf8, int[] utf8Ends) {
    int count = kinds.length;
    if (count == 0
        || sizes.length != count
        || longs.length != count
        || doubles.length != count
        || utf8Ends.length != count
        || kinds[0] != LIST) {
      throw new IllegalArgumentException("a list parameter is a LIST node with its elements");
    }
    Reader reader = new Reader(kinds, sizes, longs, doubles, utf8, utf8Ends);
    LogicalType type = reader.type(0);
    if (reader.end != count) {
      throw new IllegalArgumentException("a list parameter has nodes after its list");
    }
    if (leafType(type).id() == LogicalTypeId.ANY) {
      type = withLeaf(type, LogicalType.STRING);
    }
    return reader.build(type);
  }

  /** The complete {@code LIST} type. */
  public LogicalType type() {
    return type;
  }

  /** The nesting depth: 1 for a list of scalars. */
  public int depth() {
    return valid.length;
  }

  /** The number of elements at {@code level}. */
  public int size(int level) {
    return valid[level].length;
  }

  /** Whether element {@code index} of {@code level} is not null. */
  public boolean valid(int level, int index) {
    return valid[level][index];
  }

  /** Offset entry {@code index} of list level {@code level}, which is above the leaves. */
  public int offset(int level, int index) {
    return offsets[level][index];
  }

  /** The leaf type: {@code BOOL}, {@code INT64}, {@code DOUBLE} or {@code STRING}. */
  public LogicalTypeId leafType() {
    return leaf;
  }

  /** Leaf {@code index} of a {@code BOOL} or {@code INT64} list. */
  public long longAt(int index) {
    return longs[index];
  }

  /** Leaf {@code index} of a {@code DOUBLE} list. */
  public double doubleAt(int index) {
    return doubles[index];
  }

  /** The UTF-8 bytes of every leaf of a {@code STRING} list, back to back; do not modify. */
  public byte[] utf8() {
    return utf8;
  }

  /** The end of leaf {@code index}'s bytes in {@link #utf8()}; it starts at the previous end. */
  public int utf8End(int index) {
    return utf8Ends[index];
  }

  /** Native's value text, {@code [1,2]}, with an empty text for a null element. */
  public String render() {
    StringBuilder out = new StringBuilder();
    render(out, 0, 0, size(0));
    return out.toString();
  }

  private void render(StringBuilder out, int level, int from, int to) {
    out.append('[');
    for (int i = from; i < to; i++) {
      if (i > from) {
        out.append(',');
      }
      if (!valid[level][i]) {
        continue;
      }
      if (level < depth() - 1) {
        render(out, level + 1, offsets[level][i], offsets[level][i + 1]);
        continue;
      }
      if (leaf == LogicalTypeId.BOOL) {
        out.append(longs[i] != 0 ? "True" : "False");
      } else if (leaf == LogicalTypeId.INT64) {
        out.append(longs[i]);
      } else if (leaf == LogicalTypeId.DOUBLE) {
        out.append(doubleText(doubles[i]));
      } else {
        int start = i == 0 ? 0 : utf8Ends[i - 1];
        out.append(new String(utf8, start, utf8Ends[i] - start, StandardCharsets.UTF_8));
      }
    }
    out.append(']');
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof ListConstant that
        && type.equals(that.type)
        && Arrays.deepEquals(offsets, that.offsets)
        && Arrays.deepEquals(valid, that.valid)
        && Arrays.equals(longs, that.longs)
        && Arrays.equals(doubleBits(doubles), doubleBits(that.doubles))
        && Arrays.equals(utf8, that.utf8)
        && Arrays.equals(utf8Ends, that.utf8Ends);
  }

  @Override
  public int hashCode() {
    return 31 * type.hashCode() + Arrays.hashCode(utf8Ends) + Arrays.hashCode(longs);
  }

  @Override
  public String toString() {
    return render();
  }

  private static long[] doubleBits(double[] values) {
    long[] bits = new long[values.length];
    for (int i = 0; i < values.length; i++) {
      bits[i] = Double.doubleToRawLongBits(values[i]);
    }
    return bits;
  }

  /**
   * Native's text of a {@code DOUBLE} converted to {@code STRING} ({@code std::to_string}, six
   * decimals, ties to even on the exact binary value).
   */
  static String doubleText(double value) {
    if (Double.isNaN(value)) {
      return "nan";
    }
    if (Double.isInfinite(value)) {
      return value > 0 ? "inf" : "-inf";
    }
    String text = new BigDecimal(value).setScale(6, RoundingMode.HALF_EVEN).toPlainString();
    return value == 0 && Double.doubleToRawLongBits(value) != 0 ? "-" + text : text;
  }

  private static LogicalType leafType(LogicalType type) {
    LogicalType current = type;
    while (current.id() == LogicalTypeId.LIST) {
      current = CastRules.elementType(current);
    }
    return current;
  }

  private static LogicalType withLeaf(LogicalType type, LogicalType leaf) {
    return type.id() == LogicalTypeId.LIST
        ? LogicalType.list(withLeaf(CastRules.elementType(type), leaf))
        : leaf;
  }

  /** The pre-order encoding of Java values, grown geometrically. */
  private static final class Nodes {
    byte[] kinds = new byte[16];
    int[] sizes = new int[16];
    long[] longs = new long[16];
    double[] doubles = new double[16];
    int[] utf8Ends = new int[16];
    byte[] utf8 = new byte[64];
    int count;
    int utf8Length;

    void add(Object value) {
      int node = next();
      switch (value) {
        case null -> kinds[node] = NULL;
        case Boolean b -> {
          kinds[node] = BOOL;
          longs[node] = b ? 1 : 0;
        }
        case Long l -> integer(node, l);
        case Integer i -> integer(node, i);
        case Short s -> integer(node, s);
        case Byte b -> integer(node, b);
        case Double d -> floating(node, d);
        case Float f -> floating(node, f);
        case String text -> {
          kinds[node] = STRING;
          byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
          if (utf8Length + bytes.length > utf8.length) {
            utf8 = Arrays.copyOf(utf8, Math.max(utf8Length + bytes.length, 2 * utf8.length));
          }
          System.arraycopy(bytes, 0, utf8, utf8Length, bytes.length);
          utf8Length += bytes.length;
        }
        case List<?> list -> {
          kinds[node] = LIST;
          sizes[node] = list.size();
          // A node's end is the running end at the node itself, before its elements.
          utf8Ends[node] = utf8Length;
          for (Object element : list) {
            add(element);
          }
          return;
        }
        default ->
            throw new IllegalArgumentException(
                "a list parameter element cannot be a " + value.getClass().getSimpleName());
      }
      utf8Ends[node] = utf8Length;
    }

    private void integer(int node, long value) {
      kinds[node] = INT64;
      longs[node] = value;
    }

    private void floating(int node, double value) {
      kinds[node] = DOUBLE;
      doubles[node] = value;
    }

    private int next() {
      if (count == kinds.length) {
        int grown = 2 * count;
        kinds = Arrays.copyOf(kinds, grown);
        sizes = Arrays.copyOf(sizes, grown);
        longs = Arrays.copyOf(longs, grown);
        doubles = Arrays.copyOf(doubles, grown);
        utf8Ends = Arrays.copyOf(utf8Ends, grown);
      }
      return count++;
    }
  }

  /** Types a pre-order encoding, then lays it out per level. */
  private static final class Reader {
    private final byte[] kinds;
    private final int[] sizes;
    private final long[] longs;
    private final double[] doubles;
    private final byte[] utf8;
    private final int[] utf8Ends;
    private int end;

    Reader(byte[] kinds, int[] sizes, long[] longs, double[] doubles, byte[] utf8, int[] ends) {
      this.kinds = kinds;
      this.sizes = sizes;
      this.longs = longs;
      this.doubles = doubles;
      this.utf8 = utf8;
      this.utf8Ends = ends;
    }

    /** The type of the node at {@code node}; {@link #end} becomes the node after its subtree. */
    LogicalType type(int node) {
      if (node >= kinds.length) {
        throw new IllegalArgumentException("a list parameter ends inside a list");
      }
      byte kind = kinds[node];
      if (kind == STRING) {
        int start = node == 0 ? 0 : utf8Ends[node - 1];
        if (start > utf8Ends[node] || utf8Ends[node] > utf8.length) {
          throw new IllegalArgumentException("a list parameter string is out of range");
        }
        if (!validUtf8(utf8, start, utf8Ends[node])) {
          throw new IllegalArgumentException("a list parameter string is not valid UTF-8");
        }
      }
      end = node + 1;
      return switch (kind) {
        case NULL -> LogicalType.of(LogicalTypeId.ANY);
        case BOOL -> LogicalType.BOOL;
        case INT64 -> LogicalType.INT64;
        case DOUBLE -> LogicalType.of(LogicalTypeId.DOUBLE);
        case STRING -> LogicalType.STRING;
        case LIST -> {
          if (sizes[node] < 0) {
            throw new IllegalArgumentException("a list parameter list has a negative size");
          }
          LogicalType element = LogicalType.of(LogicalTypeId.ANY);
          int child = node + 1;
          for (int i = 0; i < sizes[node]; i++) {
            LogicalType childType = type(child);
            child = end;
            element = parameterMax(element, childType, i == 0);
          }
          end = child;
          yield LogicalType.list(element);
        }
        default -> throw new IllegalArgumentException("a list parameter node kind " + kind);
      };
    }

    /** Native {@code tryGetMaxParameterType}: {@code STRING} absorbs any type at one list. */
    private static LogicalType parameterMax(LogicalType left, LogicalType right, boolean first) {
      if (first) {
        return right;
      }
      if (left.id() == LogicalTypeId.STRING || right.id() == LogicalTypeId.STRING) {
        return LogicalType.STRING;
      }
      LogicalType joined = logicalMax(left, right);
      if (joined == null) {
        throw new IllegalArgumentException(
            "Runtime exception: Cannot convert Python object to Lbug value : "
                + left
                + "  is incompatible with "
                + right);
      }
      return joined;
    }

    /** Native {@code tryGetMaxLogicalType} over the types a list parameter holds. */
    private static LogicalType logicalMax(LogicalType left, LogicalType right) {
      if (left.id() == LogicalTypeId.ANY) {
        return right;
      }
      if (right.id() == LogicalTypeId.ANY || left.equals(right)) {
        return left;
      }
      if ((left.id() == LogicalTypeId.INT64 && right.id() == LogicalTypeId.DOUBLE)
          || (left.id() == LogicalTypeId.DOUBLE && right.id() == LogicalTypeId.INT64)) {
        return LogicalType.of(LogicalTypeId.DOUBLE);
      }
      if (left.id() == LogicalTypeId.LIST && right.id() == LogicalTypeId.LIST) {
        LogicalType element = logicalMax(CastRules.elementType(left), CastRules.elementType(right));
        return element == null ? null : LogicalType.list(element);
      }
      return null;
    }

    ListConstant build(LogicalType type) {
      int depth = 0;
      for (LogicalType t = type; t.id() == LogicalTypeId.LIST; t = CastRules.elementType(t)) {
        depth++;
      }
      LogicalTypeId leaf = leafType(type).id();
      IntBuffer[] levelOffsets = new IntBuffer[depth - 1];
      BoolBuffer[] levelValid = new BoolBuffer[depth];
      for (int level = 0; level < depth; level++) {
        levelValid[level] = new BoolBuffer();
        if (level < depth - 1) {
          levelOffsets[level] = new IntBuffer();
          levelOffsets[level].add(0);
        }
      }
      LongBuffer leafLongs = new LongBuffer();
      DoubleBuffer leafDoubles = new DoubleBuffer();
      ByteBuffer leafBytes = new ByteBuffer();
      IntBuffer leafEnds = new IntBuffer();
      // Node 0 is the list itself: its elements are level 0.
      int node = 1;
      for (int i = 0; i < sizes[0]; i++) {
        node =
            place(
                node,
                0,
                depth,
                leaf,
                levelOffsets,
                levelValid,
                leafLongs,
                leafDoubles,
                leafBytes,
                leafEnds);
      }
      int[][] offsets = new int[depth - 1][];
      boolean[][] valid = new boolean[depth][];
      for (int level = 0; level < depth; level++) {
        valid[level] = levelValid[level].toArray();
        if (level < depth - 1) {
          offsets[level] = levelOffsets[level].toArray();
        }
      }
      return new ListConstant(
          type,
          offsets,
          valid,
          leafLongs.toArray(),
          leafDoubles.toArray(),
          leafBytes.toArray(),
          leafEnds.toArray());
    }

    /** Places the subtree at {@code node} as an element of {@code level}; returns the next node. */
    private int place(
        int node,
        int level,
        int depth,
        LogicalTypeId leaf,
        IntBuffer[] offsets,
        BoolBuffer[] valid,
        LongBuffer leafLongs,
        DoubleBuffer leafDoubles,
        ByteBuffer leafBytes,
        IntBuffer leafEnds) {
      byte kind = kinds[node];
      boolean isNull = kind == NULL;
      valid[level].add(!isNull);
      if (level < depth - 1) {
        int child = node + 1;
        int count = isNull ? 0 : sizes[node];
        for (int i = 0; i < count; i++) {
          child =
              place(
                  child,
                  level + 1,
                  depth,
                  leaf,
                  offsets,
                  valid,
                  leafLongs,
                  leafDoubles,
                  leafBytes,
                  leafEnds);
        }
        offsets[level].add(valid[level + 1].size);
        return child;
      }
      if (leaf == LogicalTypeId.BOOL || leaf == LogicalTypeId.INT64) {
        leafLongs.add(isNull ? 0 : longs[node]);
      } else if (leaf == LogicalTypeId.DOUBLE) {
        leafDoubles.add(isNull ? 0 : kind == INT64 ? (double) longs[node] : doubles[node]);
      } else {
        if (!isNull) {
          text(node, leafBytes);
        }
        leafEnds.add(leafBytes.size);
      }
      skip(node);
      return end;
    }

    /** Native's {@code STRING} text of the node at {@code node}, a leaf or a nested list. */
    private void text(int node, ByteBuffer out) {
      switch (kinds[node]) {
        case BOOL -> out.add(longs[node] != 0 ? "True" : "False");
        case INT64 -> out.add(Long.toString(longs[node]));
        case DOUBLE -> out.add(doubleText(doubles[node]));
        case STRING -> {
          int start = node == 0 ? 0 : utf8Ends[node - 1];
          out.add(utf8, start, utf8Ends[node] - start);
        }
        case LIST -> {
          out.add("[");
          int child = node + 1;
          for (int i = 0; i < sizes[node]; i++) {
            if (i > 0) {
              out.add(",");
            }
            if (kinds[child] != NULL) {
              text(child, out);
            }
            skip(child);
            child = end;
          }
          out.add("]");
        }
        default -> {}
      }
    }

    /** Sets {@link #end} to the node after the subtree at {@code node}. */
    private void skip(int node) {
      int next = node + 1;
      if (kinds[node] == LIST) {
        for (int i = 0; i < sizes[node]; i++) {
          skip(next);
          next = end;
        }
      }
      end = next;
    }

    private static boolean validUtf8(byte[] bytes, int from, int to) {
      try {
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes, from, to - from));
        return true;
      } catch (java.nio.charset.CharacterCodingException invalid) {
        return false;
      }
    }
  }

  private static final class IntBuffer {
    int[] values = new int[16];
    int size;

    void add(int value) {
      if (size == values.length) {
        values = Arrays.copyOf(values, 2 * size);
      }
      values[size++] = value;
    }

    int[] toArray() {
      return Arrays.copyOf(values, size);
    }
  }

  private static final class LongBuffer {
    long[] values = new long[16];
    int size;

    void add(long value) {
      if (size == values.length) {
        values = Arrays.copyOf(values, 2 * size);
      }
      values[size++] = value;
    }

    long[] toArray() {
      return Arrays.copyOf(values, size);
    }
  }

  private static final class DoubleBuffer {
    double[] values = new double[16];
    int size;

    void add(double value) {
      if (size == values.length) {
        values = Arrays.copyOf(values, 2 * size);
      }
      values[size++] = value;
    }

    double[] toArray() {
      return Arrays.copyOf(values, size);
    }
  }

  private static final class BoolBuffer {
    boolean[] values = new boolean[16];
    int size;

    void add(boolean value) {
      if (size == values.length) {
        values = Arrays.copyOf(values, 2 * size);
      }
      values[size++] = value;
    }

    boolean[] toArray() {
      return Arrays.copyOf(values, size);
    }
  }

  private static final class ByteBuffer {
    byte[] values = new byte[64];
    int size;

    void add(String text) {
      byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
      add(bytes, 0, bytes.length);
    }

    void add(byte[] bytes, int from, int length) {
      if (size + length > values.length) {
        values = Arrays.copyOf(values, Math.max(size + length, 2 * values.length));
      }
      System.arraycopy(bytes, from, values, size, length);
      size += length;
    }

    byte[] toArray() {
      return Arrays.copyOf(values, size);
    }
  }
}
