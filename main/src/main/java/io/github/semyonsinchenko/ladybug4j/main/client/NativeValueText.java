package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Native {@code v0.22.1} value text ({@code ValueVector} to-string rendering, as {@code
 * arrow_row_batch.cpp} puts it into conversion errors) for the query-admitted types: integers in
 * decimal, Booleans as {@code True}/{@code False}, dates as {@code YYYY-MM-DD}, strings as their
 * text, internal IDs as {@code table:offset}, lists as {@code [a,b]}, structs as {@code {a: 1, b:
 * x}}, maps as {@code {k=v, k2=v2}}, a union as its active value, and a null as the empty text.
 * Used only on failure paths; it allocates freely.
 *
 * <p>Lifetime: stateless utility.
 */
final class NativeValueText {

  private NativeValueText() {}

  /** The native text of row {@code row} of {@code view}, a vector of complete type {@code type}. */
  static String render(VectorView view, int row, LogicalType type) {
    StringBuilder out = new StringBuilder();
    append(out, view, row, type);
    return out.toString();
  }

  private static void append(StringBuilder out, VectorView view, int row, LogicalType type) {
    if (!view.isValid(row)) {
      return;
    }
    switch (type.id()) {
      case BOOL -> out.append(view.getBoolean(row) ? "True" : "False");
      case INT64, SERIAL -> out.append(view.getLong(row));
      case INT32 -> out.append(view.getInt(row));
      case INT16 -> out.append(view.getShort(row));
      case INT8 -> out.append(view.getByte(row));
      case DATE -> out.append(DateParser.format(view.getInt(row)));
      case STRING -> {
        long start = view.utf8Start(row);
        byte[] bytes =
            view.data().asSlice(start, view.utf8End(row) - start).toArray(ValueLayout.JAVA_BYTE);
        out.append(new String(bytes, StandardCharsets.UTF_8));
      }
      case INTERNAL_ID -> out.append(view.tableIdAt(row)).append(':').append(view.offsetAt(row));
      case LIST, ARRAY -> {
        LogicalType child = CastRules.elementType(type);
        VectorView elements = view.child(0);
        boolean list = type.id() == LogicalTypeId.LIST;
        int start = list ? view.listStart(row) : row * listSize(type);
        int end = list ? view.listEnd(row) : start + listSize(type);
        out.append('[');
        for (int e = start; e < end; e++) {
          if (e > start) {
            out.append(',');
          }
          append(out, elements, e, child);
        }
        out.append(']');
      }
      case MAP -> {
        VectorView entries = view.child(0);
        LogicalType key = CastRules.mapKeyType(type);
        LogicalType value = CastRules.mapValueType(type);
        out.append('{');
        for (int e = view.listStart(row); e < view.listEnd(row); e++) {
          if (e > view.listStart(row)) {
            out.append(", ");
          }
          append(out, entries.child(0), e, key);
          out.append('=');
          append(out, entries.child(1), e, value);
        }
        out.append('}');
      }
      case STRUCT -> {
        List<LogicalType.StructField> fields = CastRules.fields(type);
        out.append('{');
        for (int k = 0; k < fields.size(); k++) {
          if (k > 0) {
            out.append(", ");
          }
          out.append(fields.get(k).name()).append(": ");
          append(out, view.child(k), row, fields.get(k).type());
        }
        out.append('}');
      }
      case UNION -> {
        int member = view.typeId(row);
        // A union's member i is native field i + 1, after the tag.
        append(
            out,
            view.child(member),
            view.unionOffset(row),
            CastRules.fields(type).get(member + 1).type());
      }
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          UINT128,
          BLOB,
          POINTER,
          UUID,
          JSON ->
          throw new IllegalStateException("no native value text for " + type);
    }
  }

  private static int listSize(LogicalType type) {
    return (int) ((LogicalType.ArrayTypeInfo) type.extraTypeInfo()).numElements();
  }
}
