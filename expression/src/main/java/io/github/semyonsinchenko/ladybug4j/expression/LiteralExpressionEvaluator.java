package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;

/**
 * Native {@code LiteralExpressionEvaluator}: a one-row flat vector filled once at creation. The
 * evaluator owns a one-row flat chunk holding it; evaluation does nothing.
 */
final class LiteralExpressionEvaluator implements ExpressionEvaluator {

  private final ExpressionDescription.Literal description;
  private final DataChunk chunk;
  private final ValueVector result;

  private LiteralExpressionEvaluator(
      ExpressionDescription.Literal description, DataChunk chunk, ValueVector result) {
    this.description = description;
    this.chunk = chunk;
    this.result = result;
  }

  static LiteralExpressionEvaluator create(
      ExpressionDescription.Literal literal, MemoryGovernor governor, MemoryScope scope) {
    DataChunk chunk = DataChunk.create(1, governor, scope);
    try {
      chunk.setFlatSingleValue(0);
      chunk.setCount(1);
      ValueVector vector =
          ValueVector.allocate(layoutOf(literal), 1, chunk.state(), governor, scope);
      try {
        if (vector.layout().isNested()) {
          if (literal.value() == null) {
            // A nested null literal is the shared placeholder row, which for a union is the null
            // row referencing a null member-zero value.
            try (NestedValues nulls = new NestedValues(vector.layout(), governor)) {
              nulls.appendPlaceholders(vector, 0, 1);
            }
          } else {
            fillList(vector, (java.util.List<?>) literal.value());
          }
        } else {
          fill(vector, literal.value());
        }
        vector.setBaseAndCount(0, 1);
        chunk.setVector(0, vector);
      } catch (RuntimeException | Error failure) {
        vector.close();
        throw failure;
      }
      return new LiteralExpressionEvaluator(literal, chunk, vector);
    } catch (RuntimeException | Error failure) {
      chunk.close();
      throw failure;
    }
  }

  private static VectorLayout layoutOf(ExpressionDescription.Literal literal) {
    LogicalTypeId type = literal.type();
    // A null literal of ANY type takes any layout; the Boolean one is the smallest.
    if (type == LogicalTypeId.ANY) {
      return VectorLayout.booleanLayout(true);
    }
    // A nested literal is the typed null of an implicit cast; its layout is complete.
    if (type == LogicalTypeId.LIST
        || type == LogicalTypeId.ARRAY
        || type == LogicalTypeId.STRUCT
        || type == LogicalTypeId.MAP
        || type == LogicalTypeId.UNION) {
      return NestedVectors.layoutOf(literal.logicalType());
    }
    // An ID literal is a typed null, so its layout needs validity.
    if (type == LogicalTypeId.INTERNAL_ID) {
      return VectorLayout.internalId(true);
    }
    if (!FunctionRegistry.isKernelInteger(type)
        && type != LogicalTypeId.INT128
        && type != LogicalTypeId.UINT128
        && type != LogicalTypeId.INTERVAL
        && type != LogicalTypeId.DECIMAL
        && type != LogicalTypeId.DOUBLE
        && type != LogicalTypeId.FLOAT
        && type != LogicalTypeId.DATE
        && !TimestampText.isTimestamp(type)
        && type != LogicalTypeId.STRING
        && type != LogicalTypeId.BLOB
        && type != LogicalTypeId.UUID
        && type != LogicalTypeId.JSON
        && type != LogicalTypeId.BOOL) {
      throw new IllegalArgumentException("no literal layout for " + type);
    }
    return VectorLayout.forPhysicalType(literal.logicalType().physicalType());
  }

  /** Writes one {@code LIST(STRING)} row, the LABEL rewrite's table-indexed label list. */
  private static void fillList(ValueVector vector, java.util.List<?> values) {
    ValueVector elements = vector.child(0);
    vector.ensureChildCapacity(0, values.size());
    for (int i = 0; i < values.size(); i++) {
      Utf8Constant text = (Utf8Constant) values.get(i);
      elements.appendUtf8(i, text.bytes(), 0, text.length());
    }
    elements.setBaseAndCount(0, values.size());
    vector.setListOffset(0, 0);
    vector.setListOffset(1, values.size());
  }

  private static void fill(ValueVector vector, Object value) {
    switch (value) {
      case null -> {
        if (vector.layout().form() == VectorLayout.Form.UTF8) {
          vector.appendUtf8(0, new byte[0]);
        }
        vector.setNull(0);
      }
      case Boolean b -> vector.setBoolean(0, b);
      case Long l -> vector.setLong(0, l);
      case Short s -> vector.setShort(0, s);
      case Byte b -> vector.setByte(0, b);
      case Int128 i -> vector.setInt128(0, i.low(), i.high());
      // The exact bits of the bound constant: unboxing keeps a NaN's payload.
      case Double d -> vector.setDouble(0, d);
      case Float f -> vector.setFloat(0, f);
      // A DATE day count or a 32-bit integer constant.
      case Integer integer -> vector.setInt(0, integer);
      case Utf8Constant text -> vector.appendUtf8(0, text.bytes(), 0, text.length());
      default -> throw new AssertionError("unexpected literal value " + value.getClass());
    }
  }

  @Override
  public ValueVector resultVector() {
    return result;
  }

  @Override
  public DataChunk ownedResultChunk() {
    return chunk;
  }

  @Override
  public boolean isResultFlat() {
    return true;
  }

  @Override
  public void evaluate() {}

  @Override
  public boolean select(DataChunk ignored) {
    return Selections.select(result, true, chunk, description.source());
  }

  @Override
  public void close() {
    chunk.close();
  }
}
