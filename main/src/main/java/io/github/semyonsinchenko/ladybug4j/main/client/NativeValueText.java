package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.function.string.BlobUuidText;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Native {@code v0.22.1} value text ({@code ValueVector} to-string rendering, as {@code
 * arrow_row_batch.cpp} puts it into conversion errors) for the query-admitted types: integers in
 * decimal (unsigned ones as unsigned, {@code INT128} and {@code UINT128} included), decimals with
 * their point {@code scale} digits from the end ({@code 0.05}, {@code -1.50}), floating point in C
 * {@code %f} form ({@link #appendFixed}), Booleans as {@code True}/{@code False}, dates as {@code
 * YYYY-MM-DD}, timestamps as {@code YYYY-MM-DD hh:mm:ss[.ffffff]} ({@link TimestampText}), strings
 * as their text, internal IDs as {@code table:offset}, lists as {@code [a,b]}, structs as {@code
 * {a: 1, b: x}}, maps as {@code {k=v, k2=v2}}, a union as its active value, a node as {@code {_ID:
 * 0:1, _LABEL: A, id: 2}} and a relationship as {@code (0:0)-{_LABEL: R, _ID: 2:0, w: 5}->(1:0)},
 * both without their null properties, and a null as the empty text. Used on failure paths and by
 * tests that compare results with native shell captures; it allocates freely.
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
      case INT128 -> out.append(Int128Math.toString(view.int128Low(row), view.int128High(row)));
      case UINT128 ->
          out.append(Int128Math.toUnsignedString(view.int128Low(row), view.int128High(row)));
      case DECIMAL -> appendDecimal(out, view, row, type);
      case DOUBLE -> appendFixed(out, view.getDouble(row));
      // Native promotes a FLOAT to double before formatting; the widening is exact.
      case FLOAT -> appendFixed(out, view.getFloat(row));
      case DATE -> out.append(DateParser.format(view.getInt(row)));
      // Never fails: an extreme SEC or MS value prints native's wrapped text (change 124, I3).
      case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
          out.append(TimestampText.format(type.id(), view.getLong(row)));
      // JSON renders as its bytes (change 158).
      case STRING, JSON -> {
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
      case INTERVAL -> out.append(IntervalText.format(view.int128Low(row), view.int128High(row)));
      case BLOB -> {
        long start = view.utf8Start(row);
        out.append(BlobUuidText.blobText(view.data(), start, (int) (view.utf8End(row) - start)));
      }
      case UUID -> out.append(BlobUuidText.uuidText(view.int128Low(row), view.int128High(row)));
      case ANY, POINTER -> throw new IllegalStateException("no native value text for " + type);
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
   * Native {@code DecimalType::insertDecimalPoint} text of a decimal of any physical width: the
   * scaled integer with a point {@code scale} digits from the end.
   */
  private static void appendDecimal(StringBuilder out, VectorView view, int row, LogicalType type) {
    int scale = ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
    PhysicalTypeId physical = type.physicalType();
    long low;
    long high;
    if (physical == PhysicalTypeId.INT128) {
      low = view.int128Low(row);
      high = view.int128High(row);
    } else {
      low =
          physical == PhysicalTypeId.INT64
              ? view.getLong(row)
              : physical == PhysicalTypeId.INT32 ? view.getInt(row) : view.getShort(row);
      high = low >> 63;
    }
    out.append(Int128Math.toDecimalString(low, high, scale));
  }

  /** Native {@code %f} text; see {@link FloatingText}. */
  static void appendFixed(StringBuilder out, double value) {
    FloatingText.appendFixed(out, value);
  }

  private static int listSize(LogicalType type) {
    return (int) ((LogicalType.ArrayTypeInfo) type.extraTypeInfo()).numElements();
  }
}
