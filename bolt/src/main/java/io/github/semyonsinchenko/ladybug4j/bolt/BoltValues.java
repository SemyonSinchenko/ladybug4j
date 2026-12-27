package io.github.semyonsinchenko.ladybug4j.bolt;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The Bolt 5.x form of every result type: the column check that rejects a type without one, and the
 * encoder that writes a value of a borrowed column view as PackStream.
 *
 * <p>Mapping: integers of at most 32 bits, {@code INT64} and {@code SERIAL} are Integer; {@code
 * DOUBLE} and {@code FLOAT} are Float; {@code STRING} and {@code JSON} are String; {@code BLOB} is
 * Bytes; {@code UUID} is its 36-character text; {@code INTERNAL_ID} is its element id {@code
 * "<table>:<offset>"}; {@code DATE} is Date; the timestamps without zone are LocalDateTime and
 * {@code TIMESTAMP_TZ} is DateTime at offset 0; {@code INTERVAL} is Duration; {@code LIST} and
 * {@code ARRAY} are List; {@code STRUCT} and {@code MAP} with string keys are Dictionary; a {@code
 * UNION} is its member's value; {@code NODE}, {@code REL} are Node and Relationship; a {@code
 * RECURSIVE_REL} holding its end nodes is a Path, and one holding only the inner nodes (a
 * variable-length relationship variable) is a List of Relationship, as Neo4j returns them. {@code
 * UINT64}, {@code INT128} and {@code UINT128} values are Integers, value by value: such a column,
 * like native {@code sum} over integers, usually holds 64-bit values, and a value outside the
 * signed 64-bit range fails the stream with {@code LBJ-bolt-column-type} naming its column and
 * value. {@code DECIMAL} has no exact Bolt form and is rejected, as are a map with non-string keys,
 * {@code ANY} and {@code POINTER}.
 *
 * <p>Legacy integer ids are {@code table << 48 | offset}; an offset at or above 2^48 or a table at
 * or above 2^15 fails the value.
 */
final class BoltValues {

  private static final int DATE = 0x44;
  private static final int LOCAL_DATE_TIME = 0x64;
  private static final int DATE_TIME = 0x49;
  private static final int DURATION = 0x45;
  private static final int NODE = 0x4E;
  private static final int RELATIONSHIP = 0x52;
  private static final int UNBOUND_RELATIONSHIP = 0x72;
  private static final int PATH = 0x50;

  private static final long MICROS_PER_SECOND = 1_000_000L;
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

  private BoltValues() {}

  /**
   * The encoding plan of one logical type, built once per writer: its id, its children's plans, and
   * for named fields their PackStream-encoded names and positions.
   */
  static final class Shape {
    final LogicalTypeId id;
    final Shape[] children;
    // STRUCT: every field; NODE and REL: the properties, in type order.
    final byte[][] names;
    final int[] fieldIndex;
    final long arraySize;
    // NODE and REL: positions of the built-in fields; RECURSIVE_REL: of _NODES and _RELS.
    final int idField;
    final int labelField;
    final int sourceField;
    final int destinationField;

    private Shape(
        LogicalTypeId id,
        Shape[] children,
        byte[][] names,
        int[] fieldIndex,
        long arraySize,
        int idField,
        int labelField,
        int sourceField,
        int destinationField) {
      this.id = id;
      this.children = children;
      this.names = names;
      this.fieldIndex = fieldIndex;
      this.arraySize = arraySize;
      this.idField = idField;
      this.labelField = labelField;
      this.sourceField = sourceField;
      this.destinationField = destinationField;
    }

    private static Shape leaf(LogicalTypeId id) {
      return new Shape(id, new Shape[0], new byte[0][], new int[0], 0, -1, -1, -1, -1);
    }
  }

  /**
   * Checks that every column has a Bolt form.
   *
   * @throws UnsupportedFeatureException {@code LBJ-bolt-column-type} naming the first column
   *     without one
   */
  static void check(List<String> names, List<LogicalType> types) {
    for (int c = 0; c < types.size(); c++) {
      String reason = unsupported(types.get(c));
      if (reason != null) {
        throw new UnsupportedFeatureException(
            MainContracts.BOLT_COLUMN_TYPE,
            "column '" + names.get(c) + "' has type " + types.get(c) + ", which " + reason);
      }
    }
  }

  /** Why {@code type} has no Bolt form, or {@code null} when it has one. */
  private static String unsupported(LogicalType type) {
    return switch (type.id()) {
      case BOOL,
          SERIAL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT32,
          UINT16,
          UINT8,
          UINT64,
          INT128,
          UINT128,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          STRING,
          JSON,
          BLOB,
          UUID,
          INTERNAL_ID ->
          null;
      case DECIMAL -> "has no exact Bolt form";
      case ANY, POINTER -> "is not a result value";
      case LIST -> unsupported(((LogicalType.ListTypeInfo) type.extraTypeInfo()).child());
      case ARRAY -> unsupported(((LogicalType.ArrayTypeInfo) type.extraTypeInfo()).child());
      case MAP -> {
        List<LogicalType.StructField> entry = mapEntry(type);
        yield entry.get(0).type().id() != LogicalTypeId.STRING
            ? "has keys that are not strings"
            : unsupported(entry.get(1).type());
      }
      case STRUCT, NODE, REL, RECURSIVE_REL, UNION -> {
        for (LogicalType.StructField field : fields(type)) {
          String reason = unsupported(field.type());
          if (reason != null) {
            yield reason;
          }
        }
        yield null;
      }
    };
  }

  /** The encoding plan of {@code type}, which passed {@link #check}. */
  static Shape shape(LogicalType type) {
    return switch (type.id()) {
      case BOOL,
          SERIAL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT32,
          UINT16,
          UINT8,
          UINT64,
          INT128,
          UINT128,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          STRING,
          JSON,
          BLOB,
          UUID,
          INTERNAL_ID ->
          Shape.leaf(type.id());
      case DECIMAL, ANY, POINTER -> throw new IllegalArgumentException("no Bolt form for " + type);
      case LIST ->
          new Shape(
              type.id(),
              new Shape[] {shape(((LogicalType.ListTypeInfo) type.extraTypeInfo()).child())},
              new byte[0][],
              new int[0],
              0,
              -1,
              -1,
              -1,
              -1);
      case ARRAY -> {
        LogicalType.ArrayTypeInfo array = (LogicalType.ArrayTypeInfo) type.extraTypeInfo();
        yield new Shape(
            type.id(),
            new Shape[] {shape(array.child())},
            new byte[0][],
            new int[0],
            array.numElements(),
            -1,
            -1,
            -1,
            -1);
      }
      case MAP -> {
        List<LogicalType.StructField> entry = mapEntry(type);
        yield new Shape(
            type.id(),
            new Shape[] {shape(entry.get(1).type())},
            new byte[0][],
            new int[0],
            0,
            -1,
            -1,
            -1,
            -1);
      }
      case STRUCT -> named(type, false);
      case NODE, REL -> named(type, true);
      case UNION -> {
        // Field 0 is the tag; member i is field i + 1 and child vector i.
        List<LogicalType.StructField> fields = fields(type);
        Shape[] members = new Shape[fields.size() - 1];
        for (int m = 0; m < members.length; m++) {
          members[m] = shape(fields.get(m + 1).type());
        }
        yield new Shape(type.id(), members, new byte[0][], new int[0], 0, -1, -1, -1, -1);
      }
      case RECURSIVE_REL -> {
        List<LogicalType.StructField> fields = fields(type);
        int nodes = position(fields, "_NODES");
        int rels = position(fields, "_RELS");
        Shape nodeShape =
            shape(((LogicalType.ListTypeInfo) fields.get(nodes).type().extraTypeInfo()).child());
        Shape relShape =
            shape(((LogicalType.ListTypeInfo) fields.get(rels).type().extraTypeInfo()).child());
        yield new Shape(
            type.id(),
            new Shape[] {nodeShape, relShape},
            new byte[0][],
            new int[0],
            0,
            -1,
            -1,
            nodes,
            rels);
      }
    };
  }

  /** A struct's fields, or a node's or relationship's properties with its built-in fields. */
  private static Shape named(LogicalType type, boolean graphValue) {
    List<LogicalType.StructField> fields = fields(type);
    int count = 0;
    for (LogicalType.StructField field : fields) {
      if (!graphValue || !field.name().startsWith("_")) {
        count++;
      }
    }
    Shape[] children = new Shape[count];
    byte[][] names = new byte[count][];
    int[] fieldIndex = new int[count];
    int next = 0;
    for (int f = 0; f < fields.size(); f++) {
      LogicalType.StructField field = fields.get(f);
      if (graphValue && field.name().startsWith("_")) {
        continue;
      }
      children[next] = shape(field.type());
      names[next] = packedString(field.name());
      fieldIndex[next] = f;
      next++;
    }
    return new Shape(
        type.id(),
        children,
        names,
        fieldIndex,
        0,
        graphValue ? position(fields, "_ID") : -1,
        graphValue ? position(fields, "_LABEL") : -1,
        graphValue && type.id() == LogicalTypeId.REL ? position(fields, "_SRC") : -1,
        graphValue && type.id() == LogicalTypeId.REL ? position(fields, "_DST") : -1);
  }

  /** A UTC {@code DateTime} of {@code micros} since the epoch, offset zero. */
  private static void dateTime(PackStreamWriter out, long micros) {
    out.structHeader(3, DATE_TIME);
    out.integer(Math.floorDiv(micros, MICROS_PER_SECOND));
    out.integer(Math.floorMod(micros, MICROS_PER_SECOND) * 1_000);
    out.integer(0);
  }

  /** A {@code Duration} of an interval's months-and-days word and its microseconds. */
  private static void duration(PackStreamWriter out, long word0, long micros) {
    out.structHeader(4, DURATION);
    out.integer(IntervalMath.months(word0));
    out.integer(IntervalMath.days(word0));
    out.integer(Math.floorDiv(micros, MICROS_PER_SECOND));
    out.integer(Math.floorMod(micros, MICROS_PER_SECOND) * 1_000);
  }

  /**
   * Writes row {@code row} of {@code view}, of plan {@code shape}, to {@code out}; {@code scratch}
   * holds at least 64 bytes for ids and UUID text.
   */
  static void encode(PackStreamWriter out, VectorView view, Shape shape, int row, byte[] scratch) {
    if (!view.isValid(row)) {
      out.nil();
      return;
    }
    switch (shape.id) {
      case BOOL -> out.bool(view.getBoolean(row));
      case INT64, SERIAL -> out.integer(view.getLong(row));
      case INT32 -> out.integer(view.getInt(row));
      case INT16 -> out.integer(view.getShort(row));
      case INT8 -> out.integer(view.getByte(row));
      case UINT32 -> out.integer(view.getInt(row) & 0xFFFF_FFFFL);
      case UINT16 -> out.integer(view.getShort(row) & 0xFFFF);
      case UINT8 -> out.integer(view.getByte(row) & 0xFF);
      case UINT64 -> out.integer(wide(view.getLong(row), 0, false));
      case INT128 -> out.integer(wide(view.int128Low(row), view.int128High(row), true));
      case UINT128 -> out.integer(wide(view.int128Low(row), view.int128High(row), false));
      case DOUBLE -> out.floating(view.getDouble(row));
      case FLOAT -> out.floating(view.getFloat(row));
      case STRING, JSON -> out.utf8(view.data(), view.utf8Start(row), view.utf8End(row));
      case BLOB -> out.bytes(view.data(), view.utf8Start(row), view.utf8End(row));
      case UUID -> uuid(out, view.int128Low(row), view.int128High(row), scratch);
      case INTERNAL_ID -> elementId(out, view.tableIdAt(row), view.offsetAt(row), scratch);
      case DATE -> {
        out.structHeader(1, DATE);
        out.integer(view.getInt(row));
      }
      case TIMESTAMP -> localDateTime(out, view.getLong(row), MICROS_PER_SECOND);
      case TIMESTAMP_SEC -> localDateTime(out, view.getLong(row), 1);
      case TIMESTAMP_MS -> localDateTime(out, view.getLong(row), 1_000);
      case TIMESTAMP_NS -> localDateTime(out, view.getLong(row), NANOS_PER_SECOND);
      case TIMESTAMP_TZ -> dateTime(out, view.getLong(row));
      case INTERVAL -> duration(out, view.int128Low(row), view.int128High(row));
      case LIST -> {
        int start = view.listStart(row);
        int end = view.listEnd(row);
        out.listHeader(end - start);
        VectorView elements = view.child(0);
        for (int e = start; e < end; e++) {
          encode(out, elements, shape.children[0], e, scratch);
        }
      }
      case ARRAY -> {
        int size = (int) shape.arraySize;
        int start = row * size;
        out.listHeader(size);
        VectorView elements = view.child(0);
        for (int e = start; e < start + size; e++) {
          encode(out, elements, shape.children[0], e, scratch);
        }
      }
      case MAP -> {
        int start = view.listStart(row);
        int end = view.listEnd(row);
        VectorView entries = view.child(0);
        VectorView keys = entries.child(0);
        VectorView values = entries.child(1);
        out.mapHeader(end - start);
        for (int e = start; e < end; e++) {
          if (!keys.isValid(e)) {
            throw new IllegalArgumentException("a map with a null key has no Bolt form");
          }
          out.utf8(keys.data(), keys.utf8Start(e), keys.utf8End(e));
          encode(out, values, shape.children[0], e, scratch);
        }
      }
      case STRUCT -> {
        out.mapHeader(shape.children.length);
        for (int f = 0; f < shape.children.length; f++) {
          rawName(out, shape.names[f]);
          encode(out, view.child(shape.fieldIndex[f]), shape.children[f], row, scratch);
        }
      }
      case UNION -> {
        int member = view.typeId(row);
        encode(out, view.child(member), shape.children[member], view.unionOffset(row), scratch);
      }
      case NODE -> node(out, view, shape, row, scratch);
      case REL -> relationship(out, view, shape, row, scratch, true);
      case RECURSIVE_REL -> path(out, view, shape, row, scratch);
      case DECIMAL, ANY, POINTER -> throw new IllegalStateException("no Bolt form for " + shape.id);
    }
  }

  private static void localDateTime(PackStreamWriter out, long value, long perSecond) {
    long nanosPerUnit = NANOS_PER_SECOND / perSecond;
    out.structHeader(2, LOCAL_DATE_TIME);
    out.integer(Math.floorDiv(value, perSecond));
    out.integer(Math.floorMod(value, perSecond) * nanosPerUnit);
  }

  private static void node(
      PackStreamWriter out, VectorView view, Shape shape, int row, byte[] scratch) {
    VectorView id = view.child(shape.idField);
    VectorView label = view.child(shape.labelField);
    out.structHeader(4, NODE);
    out.integer(legacyId(id.tableIdAt(row), id.offsetAt(row)));
    out.listHeader(1);
    out.utf8(label.data(), label.utf8Start(row), label.utf8End(row));
    properties(out, view, shape, row, scratch);
    elementId(out, id.tableIdAt(row), id.offsetAt(row), scratch);
  }

  private static void relationship(
      PackStreamWriter out, VectorView view, Shape shape, int row, byte[] scratch, boolean bound) {
    VectorView id = view.child(shape.idField);
    VectorView label = view.child(shape.labelField);
    if (!bound) {
      out.structHeader(4, UNBOUND_RELATIONSHIP);
      out.integer(legacyId(id.tableIdAt(row), id.offsetAt(row)));
      out.utf8(label.data(), label.utf8Start(row), label.utf8End(row));
      properties(out, view, shape, row, scratch);
      elementId(out, id.tableIdAt(row), id.offsetAt(row), scratch);
      return;
    }
    VectorView source = view.child(shape.sourceField);
    VectorView destination = view.child(shape.destinationField);
    out.structHeader(8, RELATIONSHIP);
    out.integer(legacyId(id.tableIdAt(row), id.offsetAt(row)));
    out.integer(legacyId(source.tableIdAt(row), source.offsetAt(row)));
    out.integer(legacyId(destination.tableIdAt(row), destination.offsetAt(row)));
    out.utf8(label.data(), label.utf8Start(row), label.utf8End(row));
    properties(out, view, shape, row, scratch);
    elementId(out, id.tableIdAt(row), id.offsetAt(row), scratch);
    elementId(out, source.tableIdAt(row), source.offsetAt(row), scratch);
    elementId(out, destination.tableIdAt(row), destination.offsetAt(row), scratch);
  }

  /** The non-null properties, as Neo4j omits a property that is not set. */
  private static void properties(
      PackStreamWriter out, VectorView view, Shape shape, int row, byte[] scratch) {
    int present = 0;
    for (int p = 0; p < shape.children.length; p++) {
      if (view.child(shape.fieldIndex[p]).isValid(row)) {
        present++;
      }
    }
    out.mapHeader(present);
    for (int p = 0; p < shape.children.length; p++) {
      VectorView property = view.child(shape.fieldIndex[p]);
      if (property.isValid(row)) {
        rawName(out, shape.names[p]);
        encode(out, property, shape.children[p], row, scratch);
      }
    }
  }

  /**
   * A path when the value holds its end nodes (one node more than relationships), else the list of
   * its relationships, which is what a variable-length relationship variable is in Neo4j.
   */
  private static void path(
      PackStreamWriter out, VectorView view, Shape shape, int row, byte[] scratch) {
    VectorView nodeList = view.child(shape.sourceField);
    VectorView relList = view.child(shape.destinationField);
    Shape nodeShape = shape.children[0];
    Shape relShape = shape.children[1];
    VectorView nodes = nodeList.child(0);
    VectorView rels = relList.child(0);
    int firstNode = nodeList.listStart(row);
    int nodeCount = nodeList.listEnd(row) - firstNode;
    int firstRel = relList.listStart(row);
    int relCount = relList.listEnd(row) - firstRel;
    if (nodeCount != relCount + 1) {
      out.listHeader(relCount);
      for (int r = firstRel; r < firstRel + relCount; r++) {
        relationship(out, rels, relShape, r, scratch, true);
      }
      return;
    }
    out.structHeader(3, PATH);
    out.listHeader(nodeCount);
    for (int n = firstNode; n < firstNode + nodeCount; n++) {
      node(out, nodes, nodeShape, n, scratch);
    }
    out.listHeader(relCount);
    for (int r = firstRel; r < firstRel + relCount; r++) {
      relationship(out, rels, relShape, r, scratch, false);
    }
    // Per hop: the relationship, 1-based and negative when traversed against its direction, then
    // the next node, 0-based; the first node is implied.
    VectorView nodeIds = nodes.child(nodeShape.idField);
    VectorView relSources = rels.child(relShape.sourceField);
    out.listHeader(2 * relCount);
    for (int hop = 0; hop < relCount; hop++) {
      int previous = firstNode + hop;
      boolean forward =
          relSources.tableIdAt(firstRel + hop) == nodeIds.tableIdAt(previous)
              && relSources.offsetAt(firstRel + hop) == nodeIds.offsetAt(previous);
      out.integer(forward ? hop + 1 : -(hop + 1));
      out.integer(hop + 1);
    }
  }

  /** {@code table << 48 | offset}, the deprecated integer id drivers still read. */
  /**
   * The 64-bit value of a 128-bit word pair; an unsigned 64-bit value has a high word of 0.
   *
   * @throws WideIntegerException when the value is outside the signed 64-bit range
   */
  static long wide(long low, long high, boolean signed) {
    boolean fits = signed ? high == low >> 63 : high == 0 && low >= 0;
    if (!fits) {
      throw new WideIntegerException(low, high, signed);
    }
    return low;
  }

  /** A 128-bit value outside a Bolt Integer; the writer names its column. */
  static final class WideIntegerException extends RuntimeException {
    private final long low;
    private final long high;
    private final boolean signed;

    WideIntegerException(long low, long high, boolean signed) {
      super(null, null, false, false);
      this.low = low;
      this.high = high;
      this.signed = signed;
    }

    /** The value in decimal. */
    String value() {
      java.math.BigInteger value =
          java.math.BigInteger.valueOf(high)
              .shiftLeft(64)
              .add(
                  java.math.BigInteger.valueOf(low)
                      .and(
                          java.math.BigInteger.ONE
                              .shiftLeft(64)
                              .subtract(java.math.BigInteger.ONE)));
      if (!signed && high < 0) {
        value = value.add(java.math.BigInteger.ONE.shiftLeft(128));
      }
      return value.toString();
    }
  }

  static long legacyId(long table, long offset) {
    if (offset < 0 || offset >= 1L << 48 || table < 0 || table >= 1L << 15) {
      throw new UnsupportedFeatureException(
          MainContracts.BOLT_COLUMN_TYPE,
          "internal id " + table + ":" + offset + " has no Bolt integer id");
    }
    return table << 48 | offset;
  }

  /** The element id {@code "<table>:<offset>"}, written without allocating. */
  static void elementId(PackStreamWriter out, long table, long offset, byte[] scratch) {
    int length = digits(table, scratch, 0);
    scratch[length++] = ':';
    length = digits(offset, scratch, length);
    out.asciiFromScratch(scratch, length);
  }

  /** The unsigned decimal digits of {@code value} at {@code at}; returns the end. */
  private static int digits(long value, byte[] scratch, int at) {
    if (value == 0) {
      scratch[at] = '0';
      return at + 1;
    }
    int end = at + 20;
    int position = end;
    long rest = value;
    while (rest != 0) {
      scratch[--position] = (byte) ('0' + Long.remainderUnsigned(rest, 10));
      rest = Long.divideUnsigned(rest, 10);
    }
    int length = end - position;
    System.arraycopy(scratch, position, scratch, at, length);
    return at + length;
  }

  /** Native UUID text: the high word is stored with its top bit flipped. */
  private static void uuid(PackStreamWriter out, long low, long high, byte[] scratch) {
    long unflipped = high ^ Long.MIN_VALUE;
    int length = 0;
    for (int nibble = 0; nibble < 32; nibble++) {
      if (nibble == 8 || nibble == 12 || nibble == 16 || nibble == 20) {
        scratch[length++] = '-';
      }
      long word = nibble < 16 ? unflipped : low;
      int shift = (15 - (nibble & 15)) * 4;
      scratch[length++] = HEX[(int) ((word >>> shift) & 0xF)];
    }
    out.asciiFromScratch(scratch, length);
  }

  private static void rawName(PackStreamWriter out, byte[] packed) {
    out.rawBytes(packed, 0, packed.length);
  }

  /** {@code name} as a complete PackStream string: header and UTF-8 bytes. */
  private static byte[] packedString(String name) {
    PackStreamWriter writer = new PackStreamWriter(name.length() + 8);
    writer.string(name);
    return java.util.Arrays.copyOf(writer.buffer(), writer.length());
  }

  private static List<LogicalType.StructField> fields(LogicalType type) {
    return ((LogicalType.StructTypeInfo) type.extraTypeInfo()).fields();
  }

  private static List<LogicalType.StructField> mapEntry(LogicalType type) {
    return fields(((LogicalType.ListTypeInfo) type.extraTypeInfo()).child());
  }

  private static int position(List<LogicalType.StructField> fields, String name) {
    for (int f = 0; f < fields.size(); f++) {
      if (fields.get(f).name().equals(name)) {
        return f;
      }
    }
    throw new IllegalArgumentException("graph value without field " + name);
  }
}
