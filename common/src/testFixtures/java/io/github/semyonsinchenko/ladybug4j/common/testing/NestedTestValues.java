package io.github.semyonsinchenko.ladybug4j.common.testing;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Test-only construction and reading of nested vectors from plain Java values, so tests can state
 * nested inputs and expected outputs directly. Values: {@code null}; a {@link List} for {@code
 * LIST}, {@code ARRAY}, and {@code MAP} (whose entries are {@link Struct}s of key and value); a
 * {@link Struct} for {@code STRUCT}; a {@link Union} for {@code UNION}; and {@link Boolean}, {@link
 * Byte}, {@link Short}, {@link Integer}, {@link Long}, {@link Float}, {@link Double}, {@link
 * String}, or {@link InternalId} leaves by layout; a null union is written as a null value of
 * member zero, and fixed-width leaves read back by width. Construction and reading recurse per
 * value and allocate objects: never use this in production or measured loops.
 */
public final class NestedTestValues {

  private NestedTestValues() {}

  /** A struct value: the field values in declaration order. */
  public record Struct(List<Object> fields) {
    public Struct {
      fields = java.util.Collections.unmodifiableList(new ArrayList<>(fields));
    }
  }

  /** A dense-union value: the member type ID and the member value. */
  public record Union(int tag, Object value) {}

  /** A struct of {@code fields}. */
  public static Struct struct(Object... fields) {
    return new Struct(Arrays.asList(fields));
  }

  /** A union value of member {@code tag}. */
  public static Union union(int tag, Object value) {
    return new Union(tag, value);
  }

  /** A list value; unlike {@link List#of}, elements may be null. */
  public static List<Object> list(Object... elements) {
    return Arrays.asList(elements);
  }

  /**
   * A batch vector of {@code type}'s execution layout and capacity {@code values.size()} holding
   * {@code values}, with its window published.
   */
  public static ValueVector vector(
      LogicalType type,
      List<?> values,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope) {
    VectorLayout layout = NestedVectors.layoutOf(type);
    ValueVector vector = ValueVector.allocate(layout, values.size(), state, governor, scope, 0);
    write(vector, values);
    return vector;
  }

  /**
   * Writes {@code values} into rows {@code [0, values.size())} of an empty vector and publishes.
   */
  public static void write(ValueVector vector, List<?> values) {
    for (int row = 0; row < values.size(); row++) {
      writeValue(vector, row, values.get(row));
    }
    vector.setBaseAndCount(0, values.size());
  }

  /** The value of view row {@code row}; see the class description for the representation. */
  public static Object read(VectorView view, int row) {
    VectorLayout layout = view.layout();
    if (!view.isValid(row)) {
      return null;
    }
    return switch (layout.form()) {
      case BOOLEAN -> view.getBoolean(row);
      case FIXED_WIDTH ->
          switch (layout.byteWidth()) {
            case 1 -> view.getByte(row);
            case 2 -> view.getShort(row);
            case 4 -> view.getInt(row);
            case 8 -> view.getLong(row);
            case 16 -> new Int128(view.int128Low(row), view.int128High(row));
            default -> throw new IllegalArgumentException("width " + layout.byteWidth());
          };
      case UTF8 -> {
        long start = view.utf8Start(row);
        byte[] bytes =
            view.data()
                .asSlice(start, view.utf8End(row) - start)
                .toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        yield new String(bytes, StandardCharsets.UTF_8);
      }
      case INTERNAL_ID -> new InternalId(view.tableIdAt(row), view.offsetAt(row));
      case LIST -> {
        List<Object> values = new ArrayList<>();
        for (int e = view.listStart(row); e < view.listEnd(row); e++) {
          values.add(read(view.child(0), e));
        }
        yield values;
      }
      case FIXED_LIST -> {
        int size = layout.listSize();
        List<Object> values = new ArrayList<>();
        for (int k = 0; k < size; k++) {
          values.add(read(view.child(0), row * size + k));
        }
        yield values;
      }
      case STRUCT -> {
        List<Object> fields = new ArrayList<>();
        for (int k = 0; k < view.childCount(); k++) {
          fields.add(read(view.child(k), row));
        }
        yield new Struct(fields);
      }
      case DENSE_UNION ->
          new Union(view.typeId(row), read(view.child(view.typeId(row)), view.unionOffset(row)));
      case UNSUPPORTED -> throw new IllegalArgumentException(layout.toString());
    };
  }

  /** Every value of {@code view}'s rows. */
  public static List<Object> readAll(VectorView view) {
    List<Object> values = new ArrayList<>(view.count());
    for (int row = 0; row < view.count(); row++) {
      values.add(read(view, row));
    }
    return values;
  }

  private static void writeValue(ValueVector vector, int row, Object value) {
    VectorLayout layout = vector.layout();
    if (value == null) {
      vector.setNull(row);
      writePlaceholder(vector, row);
      return;
    }
    if (layout.nullable()) {
      vector.setNonNull(row);
    }
    switch (layout.form()) {
      case BOOLEAN -> vector.setBoolean(row, (Boolean) value);
      case FIXED_WIDTH -> {
        switch (layout.byteWidth()) {
          case 1 -> vector.setByte(row, (Byte) value);
          case 2 -> vector.setShort(row, (Short) value);
          case 4 ->
              vector.setInt(
                  row, value instanceof Float f ? Float.floatToRawIntBits(f) : (Integer) value);
          case 8 ->
              vector.setLong(
                  row, value instanceof Double d ? Double.doubleToRawLongBits(d) : (Long) value);
          case 16 -> {
            Int128 words = (Int128) value;
            vector.setInt128(row, words.low(), words.high());
          }
          default -> throw new IllegalArgumentException("width " + layout.byteWidth());
        }
      }
      case UTF8 -> vector.appendUtf8(row, ((String) value).getBytes(StandardCharsets.UTF_8));
      case INTERNAL_ID -> vector.setId(row, (InternalId) value);
      case LIST -> {
        List<?> elements = (List<?>) value;
        ValueVector child = vector.child(0);
        int start = child.count();
        vector.ensureChildCapacity(0, start + elements.size());
        for (int i = 0; i < elements.size(); i++) {
          writeValue(child, start + i, elements.get(i));
        }
        child.setBaseAndCount(0, start + elements.size());
        vector.setListOffset(row, start);
        vector.setListOffset(row + 1, start + elements.size());
      }
      case FIXED_LIST -> {
        List<?> elements = (List<?>) value;
        int size = layout.listSize();
        if (elements.size() != size) {
          throw new IllegalArgumentException("ARRAY of size " + size + " got " + elements);
        }
        for (int i = 0; i < size; i++) {
          writeValue(vector.child(0), row * size + i, elements.get(i));
        }
      }
      case STRUCT -> {
        List<Object> fields = ((Struct) value).fields();
        for (int k = 0; k < vector.childCount(); k++) {
          writeValue(vector.child(k), row, fields.get(k));
        }
      }
      case DENSE_UNION -> {
        Union union = (Union) value;
        ValueVector member = vector.child(union.tag());
        int offset = member.count();
        vector.ensureChildCapacity(union.tag(), offset + 1);
        writeValue(member, offset, union.value());
        member.setBaseAndCount(0, offset + 1);
        vector.setUnionRow(row, (byte) union.tag(), offset);
      }
      case UNSUPPORTED -> throw new IllegalArgumentException(layout.toString());
    }
  }

  /** Keeps offsets monotonic and tied children defined for a null row. */
  private static void writePlaceholder(ValueVector vector, int row) {
    switch (vector.layout().form()) {
      case UTF8 -> vector.appendUtf8(row, new byte[0]);
      case LIST -> {
        int end = vector.child(0).count();
        vector.setListOffset(row, end);
        vector.setListOffset(row + 1, end);
      }
      case FIXED_LIST -> {
        int size = vector.layout().listSize();
        for (int i = 0; i < size; i++) {
          writePlaceholderLeaf(vector.child(0), row * size + i);
        }
      }
      case STRUCT -> {
        for (int k = 0; k < vector.childCount(); k++) {
          writePlaceholderLeaf(vector.child(k), row);
        }
      }
      case DENSE_UNION -> {
        ValueVector member = vector.child(0);
        int offset = member.count();
        vector.ensureChildCapacity(0, offset + 1);
        writeValue(member, offset, null);
        member.setBaseAndCount(0, offset + 1);
        vector.setNullUnionRow(row, offset);
      }
      case BOOLEAN, FIXED_WIDTH, INTERNAL_ID, UNSUPPORTED -> {}
    }
  }

  private static void writePlaceholderLeaf(ValueVector vector, int row) {
    if (vector.layout().form() == VectorLayout.Form.DENSE_UNION) {
      writeValue(vector, row, new Union(0, null));
    } else {
      writeValue(vector, row, null);
    }
  }
}
