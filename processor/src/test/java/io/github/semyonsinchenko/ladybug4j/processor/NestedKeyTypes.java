package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;

import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import java.util.ArrayList;
import java.util.List;

/**
 * Nested key and payload types for hash-table and operator tests, each with sample values that
 * cover empty and null children, nested nulls, order and length differences, later-field
 * differences, and equal payload bytes under different union members. Values follow {@link
 * NestedTestValues}; every sample list holds pairwise distinct values under native nested equality.
 */
final class NestedKeyTypes {

  private NestedKeyTypes() {}

  static final LogicalType LIST_INT64 = LogicalType.list(LogicalType.INT64);
  static final LogicalType ARRAY_STRING = LogicalType.array(LogicalType.STRING, 2);
  static final LogicalType STRUCT_INT64_STRING =
      LogicalType.struct(
          List.of(
              new StructField("a", LogicalType.INT64), new StructField("b", LogicalType.STRING)));
  static final LogicalType MAP_STRING_INT64 =
      LogicalType.map(LogicalType.STRING, LogicalType.INT64);
  static final LogicalType UNION_INT64_INT64 =
      LogicalType.union(
          List.of(
              new StructField("x", LogicalType.INT64), new StructField("y", LogicalType.INT64)));
  static final LogicalType LIST_OF_STRUCT =
      LogicalType.list(
          LogicalType.struct(
              List.of(
                  new StructField("flag", LogicalType.BOOL),
                  new StructField("items", LogicalType.list(LogicalType.INT64)))));

  static final List<LogicalType> ALL =
      List.of(
          LIST_INT64,
          ARRAY_STRING,
          STRUCT_INT64_STRING,
          MAP_STRING_INT64,
          UNION_INT64_INT64,
          LIST_OF_STRUCT);

  /** Pairwise distinct non-null values of {@code type}. */
  static List<Object> distinctValues(LogicalType type) {
    List<Object> values = new ArrayList<>();
    if (type.equals(LIST_INT64)) {
      values.add(list());
      values.add(list(1L));
      values.add(list(1L, 2L));
      values.add(list(2L, 1L));
      values.add(list(1L, (Object) null));
      values.add(list((Object) null));
      values.add(list(-7L, 0L, Long.MAX_VALUE));
    } else if (type.equals(ARRAY_STRING)) {
      values.add(list("a", "b"));
      values.add(list("b", "a"));
      values.add(list("", ""));
      values.add(list("a", null));
      values.add(list(null, null));
    } else if (type.equals(STRUCT_INT64_STRING)) {
      values.add(struct(1L, "x"));
      values.add(struct(1L, "y"));
      values.add(struct(2L, "x"));
      values.add(struct(null, "x"));
      values.add(struct(1L, null));
      values.add(struct(null, null));
    } else if (type.equals(MAP_STRING_INT64)) {
      values.add(list());
      values.add(list(struct("k", 1L)));
      values.add(list(struct("k", 2L)));
      values.add(list(struct("k", 1L), struct("j", 1L)));
      values.add(list(struct("j", 1L), struct("k", 1L)));
      values.add(list(struct("k", null)));
    } else if (type.equals(UNION_INT64_INT64)) {
      values.add(union(0, 5L));
      values.add(union(1, 5L));
      values.add(union(0, 6L));
      values.add(union(1, -1L));
      // A valid union whose active member value is null: distinct from a null union.
      values.add(union(0, null));
    } else if (type.equals(LIST_OF_STRUCT)) {
      values.add(list());
      values.add(list(struct(true, list())));
      values.add(list(struct(true, list(1L))));
      values.add(list(struct(false, list(1L))));
      values.add(list(struct(true, null)));
      values.add(list(struct(true, list(1L)), struct(false, list(2L, 3L))));
      values.add(list((Object) null));
    } else {
      throw new IllegalArgumentException(type.toString());
    }
    return values;
  }

  /**
   * Native nested key equality: nested nulls compare equal and a union's nullness is its parent
   * bit, so a valid union with a null active member value stays a non-null union.
   */
  static Object normalized(Object value) {
    return switch (value) {
      case null -> null;
      case NestedTestValues.Union union ->
          new NestedTestValues.Union(union.tag(), normalized(union.value()));
      case NestedTestValues.Struct struct -> {
        List<Object> fields = new ArrayList<>();
        for (Object field : struct.fields()) {
          fields.add(normalized(field));
        }
        yield new NestedTestValues.Struct(fields);
      }
      case List<?> elements -> {
        List<Object> out = new ArrayList<>();
        for (Object element : elements) {
          out.add(normalized(element));
        }
        yield out;
      }
      default -> value;
    };
  }
}
