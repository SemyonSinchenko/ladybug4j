package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Native {@code v0.22.1} value text ({@code ValueVector} to-string rendering, as {@code
 * arrow_row_batch.cpp} puts it into conversion errors) for the query-admitted types: integers in
 * decimal (unsigned ones as unsigned), floating point in C {@code %f} form ({@link #appendFixed}),
 * Booleans as {@code True}/{@code False}, dates as {@code YYYY-MM-DD}, strings as their text,
 * internal IDs as {@code table:offset}, lists as {@code [a,b]}, structs as {@code {a: 1, b: x}},
 * maps as {@code {k=v, k2=v2}}, a union as its active value, a node as {@code {_ID: 0:1, _LABEL: A,
 * id: 2}} and a relationship as {@code (0:0)-{_LABEL: R, _ID: 2:0, w: 5}->(1:0)}, both without
 * their null properties, and a null as the empty text. Used on failure paths and by tests that
 * compare results with native shell captures; it allocates freely.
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
      case UINT64 -> out.append(Long.toUnsignedString(view.getLong(row)));
      case UINT32 -> out.append(Integer.toUnsignedString(view.getInt(row)));
      case UINT16 -> out.append(Short.toUnsignedInt(view.getShort(row)));
      case UINT8 -> out.append(Byte.toUnsignedInt(view.getByte(row)));
      case DOUBLE -> appendFixed(out, view.getDouble(row));
      // Native promotes a FLOAT to double before formatting; the widening is exact.
      case FLOAT -> appendFixed(out, view.getFloat(row));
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
      // Native Value::toString prints a path as the struct of its _NODES and _RELS lists.
      case STRUCT, RECURSIVE_REL -> {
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
      // Native NodeVal::toString: _ID, _LABEL, then the non-null properties.
      case NODE -> {
        out.append('{');
        appendFields(out, view, row, CastRules.fields(type), 0, 2);
        out.append('}');
      }
      // Native RelVal::toString: the endpoints outside the braces, which hold _LABEL, _ID and the
      // non-null properties.
      case REL -> {
        List<LogicalType.StructField> fields = CastRules.fields(type);
        out.append('(');
        append(out, view.child(0), row, fields.get(0).type());
        out.append(")-{");
        appendFields(out, view, row, fields, 2, 4);
        out.append("}->(");
        append(out, view.child(1), row, fields.get(1).type());
        out.append(')');
      }
      case ANY,
          INT128,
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

  /**
   * Fields {@code [first, n)} of a node or relationship value: the base fields before {@code
   * properties} always, then only the non-null properties.
   */
  private static void appendFields(
      StringBuilder out,
      VectorView view,
      int row,
      List<LogicalType.StructField> fields,
      int first,
      int properties) {
    boolean separated = false;
    for (int k = first; k < fields.size(); k++) {
      VectorView child = view.child(k);
      if (k >= properties && !child.isValid(row)) {
        continue;
      }
      if (separated) {
        out.append(", ");
      }
      separated = true;
      out.append(fields.get(k).name()).append(": ");
      append(out, child, row, fields.get(k).type());
    }
  }

  /**
   * Native {@code std::to_string(double)}, which is C {@code printf("%f")}: the exact binary value
   * rounded half-even to six decimals, never in exponent form, with the sign of negative zero and
   * of values that round to zero kept, and {@code inf}, {@code -inf}, {@code nan} or {@code -nan}
   * (sign bit set) for non-finite values. {@code String.format("%f")} differs: it rounds the
   * shortest decimal representation half-up, so it prints {@code 5e-7} as {@code 0.000001} and
   * {@code 1e23} as {@code 100000000000000000000000.000000}.
   */
  static void appendFixed(StringBuilder out, double value) {
    boolean negative = (Double.doubleToRawLongBits(value) & Long.MIN_VALUE) != 0;
    if (negative) {
      out.append('-');
    }
    if (Double.isNaN(value)) {
      out.append("nan");
    } else if (Double.isInfinite(value)) {
      out.append("inf");
    } else {
      out.append(
          new BigDecimal(Math.abs(value)).setScale(6, RoundingMode.HALF_EVEN).toPlainString());
    }
  }

  private static int listSize(LogicalType type) {
    return (int) ((LogicalType.ArrayTypeInfo) type.extraTypeInfo()).numElements();
  }
}
