package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.FixedSizeBinaryVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.IntervalMonthDayNanoVector;
import org.apache.arrow.vector.LargeVarBinaryVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeStampVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.UInt2Vector;
import org.apache.arrow.vector.UInt4Vector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.IntervalUnit;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;

/**
 * Builds Arrow batches of the export's Arrow types from JSON-shaped test values: one batch per call
 * over rows {@code [from, to)}, with the vectors Arrow Java's C Data importer produces for each
 * exportable logical type.
 */
final class ArrowBatches {

  private ArrowBatches() {}

  static VectorSchemaRoot batch(
      BufferAllocator allocator, List<String> types, List<List<Object>> rows, int from, int to) {
    List<FieldVector> vectors = new ArrayList<>();
    for (int c = 0; c < types.size(); c++) {
      vectors.add(column(allocator, "c" + c, types.get(c), rows, c, from, to));
    }
    VectorSchemaRoot root = new VectorSchemaRoot(vectors);
    root.setRowCount(to - from);
    return root;
  }

  private static FieldVector column(
      BufferAllocator allocator,
      String name,
      String type,
      List<List<Object>> rows,
      int c,
      int from,
      int to) {
    int count = to - from;
    FieldVector vector = empty(allocator, name, type);
    vector.setInitialCapacity(Math.max(count, 1));
    vector.allocateNew();
    for (int i = 0; i < count; i++) {
      Object value = rows.get(from + i).get(c);
      if (value == null) {
        vector.setNull(i);
        continue;
      }
      switch (vector) {
        case BigIntVector v -> v.setSafe(i, ((Number) value).longValue());
        case IntVector v -> v.setSafe(i, ((Number) value).intValue());
        case SmallIntVector v -> v.setSafe(i, ((Number) value).shortValue());
        case TinyIntVector v -> v.setSafe(i, ((Number) value).byteValue());
        case UInt8Vector v -> v.setSafe(i, new BigInteger((String) value).longValue());
        case UInt4Vector v -> v.setSafe(i, (int) ((Number) value).longValue());
        case UInt2Vector v -> v.setSafe(i, (char) ((Number) value).longValue());
        case UInt1Vector v -> v.setSafe(i, (byte) ((Number) value).longValue());
        case DecimalVector v -> {
          // Wider than decimal precision 38 allows through the checked setters: write the bytes
          // of the scaled integer.
          BigInteger integer =
              new java.math.BigDecimal((String) value).setScale(v.getScale()).unscaledValue();
          v.getDataBuffer().setLong((long) i * 16, integer.longValue());
          v.getDataBuffer().setLong((long) i * 16 + 8, integer.shiftRight(64).longValue());
          BitVectorHelper.setBit(v.getValidityBuffer(), i);
        }
        case Float8Vector v -> v.setSafe(i, number(value));
        case Float4Vector v -> v.setSafe(i, (float) number(value));
        case DateDayVector v -> v.setSafe(i, ((Number) value).intValue());
        case TimeStampVector v -> v.setSafe(i, ((Number) value).longValue());
        case IntervalMonthDayNanoVector v -> {
          Map<?, ?> interval = (Map<?, ?>) value;
          v.setSafe(
              i,
              ((Number) interval.get("months")).intValue(),
              ((Number) interval.get("days")).intValue(),
              ((Number) interval.get("micros")).longValue() * 1000);
        }
        case BitVector v -> v.setSafe(i, (Boolean) value ? 1 : 0);
        case LargeVarCharVector v ->
            v.setSafe(i, ((String) value).getBytes(StandardCharsets.UTF_8));
        // A BLOB vector value is the lower-case hex of its bytes (change 158).
        case LargeVarBinaryVector v ->
            v.setSafe(i, java.util.HexFormat.of().parseHex((String) value));
        // A UUID vector value is its text; Arrow holds the 16 big-endian bytes.
        case FixedSizeBinaryVector v ->
            v.setSafe(i, java.util.HexFormat.of().parseHex(((String) value).replace("-", "")));
        case StructVector v -> {
          Map<?, ?> id = (Map<?, ?>) value;
          ((BigIntVector) v.getChild("offset")).setSafe(i, ((Number) id.get("offset")).longValue());
          ((BigIntVector) v.getChild("table")).setSafe(i, ((Number) id.get("table")).longValue());
          v.setIndexDefined(i);
        }
        default -> throw new IllegalStateException("unexpected vector " + vector);
      }
    }
    if (vector instanceof StructVector struct) {
      for (FieldVector child : struct.getChildrenFromFields()) {
        child.setValueCount(count);
      }
    }
    vector.setValueCount(count);
    return vector;
  }

  private static double number(Object value) {
    return value instanceof String text ? Double.parseDouble(text) : ((Number) value).doubleValue();
  }

  private static FieldVector empty(BufferAllocator allocator, String name, String type) {
    ArrowType arrowType =
        switch (type.startsWith("DECIMAL(") ? "DECIMAL" : type) {
          case "INT64", "SERIAL" -> new ArrowType.Int(64, true);
          case "INT32" -> new ArrowType.Int(32, true);
          case "INT16" -> new ArrowType.Int(16, true);
          case "INT8" -> new ArrowType.Int(8, true);
          case "UINT64" -> new ArrowType.Int(64, false);
          case "UINT32" -> new ArrowType.Int(32, false);
          case "UINT16" -> new ArrowType.Int(16, false);
          case "UINT8" -> new ArrowType.Int(8, false);
          case "INT128" -> new ArrowType.Decimal(38, 0, 128);
          // DECIMAL(p,s), exported as decimal128(p, s) since change 123.
          case "DECIMAL" -> {
            String[] parts = type.substring(8, type.length() - 1).split(",");
            yield new ArrowType.Decimal(
                Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()), 128);
          }
          case "DOUBLE" -> new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE);
          case "FLOAT" -> new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE);
          case "DATE" -> new ArrowType.Date(DateUnit.DAY);
          case "TIMESTAMP" -> new ArrowType.Timestamp(TimeUnit.MICROSECOND, null);
          case "TIMESTAMP_SEC" -> new ArrowType.Timestamp(TimeUnit.SECOND, null);
          case "TIMESTAMP_MS" -> new ArrowType.Timestamp(TimeUnit.MILLISECOND, null);
          case "TIMESTAMP_NS" -> new ArrowType.Timestamp(TimeUnit.NANOSECOND, null);
          case "TIMESTAMP_TZ" -> new ArrowType.Timestamp(TimeUnit.MICROSECOND, "UTC");
          case "INTERVAL" -> new ArrowType.Interval(IntervalUnit.MONTH_DAY_NANO);
          case "BOOL" -> ArrowType.Bool.INSTANCE;
          case "STRING", "JSON" -> ArrowType.LargeUtf8.INSTANCE;
          case "BLOB" -> ArrowType.LargeBinary.INSTANCE;
          case "UUID" -> new ArrowType.FixedSizeBinary(16);
          case "INTERNAL_ID" -> ArrowType.Struct.INSTANCE;
          default -> throw new IllegalArgumentException("unknown type " + type);
        };
    List<Field> children = null;
    if (type.equals("INTERNAL_ID")) {
      children =
          List.of(
              new Field("offset", FieldType.notNullable(new ArrowType.Int(64, true)), null),
              new Field("table", FieldType.notNullable(new ArrowType.Int(64, true)), null));
    }
    return new Field(name, FieldType.nullable(arrowType), children).createVector(allocator);
  }
}
