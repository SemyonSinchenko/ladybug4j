package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.ConstantEvaluator;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.IntegerRanges;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The binder's {@link ConstantEvaluator}: maps a constant through {@link ExpressionMapper} and runs
 * it once through the production expression evaluators, so a folded list constant has exactly the
 * values and first error execution would give it. A scalar result becomes a bound value; a nested
 * result is only evaluated.
 *
 * <p>Memory: the governor is created on the first evaluation from the caller's supplier, a child of
 * the database budget, and closed by {@link #close()}; each evaluation runs in its own scope,
 * closed before it returns, so no buffer outlives the call.
 *
 * <p>Lifetime: one per bind call. Not thread-safe.
 */
public final class ConstantExpressionEvaluator implements ConstantEvaluator, AutoCloseable {

  private final Supplier<MemoryGovernor> governors;
  private MemoryGovernor governor;

  /** An evaluator whose governor comes from {@code governors} when first needed. */
  public ConstantExpressionEvaluator(Supplier<MemoryGovernor> governors) {
    this.governors = governors;
  }

  @Override
  public BoundValue evaluate(BoundExpression constant, Utf8ConstantPool constants) {
    ExpressionDescription description = ExpressionMapper.map(constant, name -> Optional.empty());
    if (governor == null) {
      governor = governors.get();
    }
    MemoryScope scope = MemoryScope.create("constant folding", ScopeRole.QUERY);
    try (ExpressionEvaluator evaluator =
        ExpressionEvaluators.create(description, List.of(), governor, scope)) {
      evaluator.evaluate();
      ValueVector result = evaluator.resultVector();
      int row = evaluator.isResultFlat() ? result.state().selection().lastPosition() : 0;
      return value(result.view(), row, constant, constants);
    } catch (ExpressionEvaluationException failure) {
      throw failure.failure();
    } finally {
      scope.close();
    }
  }

  private static BoundValue value(
      VectorView view, int row, BoundExpression constant, Utf8ConstantPool constants) {
    if (!view.isValid(row)) {
      return new BoundValue.NullValue();
    }
    LogicalTypeId type = constant.type().id();
    if (type == LogicalTypeId.BOOL) {
      return new BoundValue.BooleanValue(view.getBoolean(row));
    }
    if (FunctionRegistry.isKernelInteger(type)) {
      // Widened as BoundValue.IntegerValue holds it: signed widths sign-extend, narrow unsigned
      // widths zero-extend, and UINT64 keeps its bit pattern.
      long value =
          switch (type.physicalType().width()) {
            case Long.BYTES -> view.getLong(row);
            case Integer.BYTES ->
                IntegerRanges.unsigned(type)
                    ? Integer.toUnsignedLong(view.getInt(row))
                    : view.getInt(row);
            case Short.BYTES ->
                IntegerRanges.unsigned(type)
                    ? Short.toUnsignedLong(view.getShort(row))
                    : view.getShort(row);
            default ->
                IntegerRanges.unsigned(type)
                    ? Byte.toUnsignedLong(view.getByte(row))
                    : view.getByte(row);
          };
      return new BoundValue.IntegerValue(type, value);
    }
    if (type == LogicalTypeId.INT128) {
      return new BoundValue.Int128Value(view.int128Low(row), view.int128High(row));
    }
    if (type == LogicalTypeId.UINT128) {
      return new BoundValue.Uint128Value(view.int128Low(row), view.int128High(row));
    }
    if (type == LogicalTypeId.DECIMAL) {
      // The scaled integer, sign-extended to two words as BoundValue.DecimalValue holds it.
      long low =
          switch (constant.type().physicalType().width()) {
            case Short.BYTES -> view.getShort(row);
            case Integer.BYTES -> view.getInt(row);
            case Long.BYTES -> view.getLong(row);
            default -> view.int128Low(row);
          };
      long high = constant.type().physicalType().width() == 16 ? view.int128High(row) : low >> 63;
      return new BoundValue.DecimalValue(low, high, constant.type());
    }
    if (type == LogicalTypeId.DOUBLE) {
      return new BoundValue.DoubleValue(view.getDouble(row));
    }
    if (type == LogicalTypeId.FLOAT) {
      return new BoundValue.FloatValue(view.getFloat(row));
    }
    if (type == LogicalTypeId.DATE) {
      return new BoundValue.DateValue(view.getInt(row));
    }
    if (TimestampText.isTimestamp(type)) {
      return new BoundValue.TimestampValue(type, view.getLong(row));
    }
    if (type == LogicalTypeId.INTERVAL) {
      long word0 = view.int128Low(row);
      return new BoundValue.IntervalValue(
          IntervalMath.months(word0), IntervalMath.days(word0), view.int128High(row));
    }
    if (type == LogicalTypeId.UUID) {
      return new BoundValue.UuidValue(view.int128Low(row), view.int128High(row));
    }
    if (type == LogicalTypeId.BLOB) {
      long start = view.utf8Start(row);
      return new BoundValue.BlobValue(
          constants.encodeBytes(
              view.data()
                  .asSlice(start, view.utf8End(row) - start)
                  .toArray(ValueLayout.JAVA_BYTE)));
    }
    if (type == LogicalTypeId.STRING || type == LogicalTypeId.JSON) {
      long start = view.utf8Start(row);
      byte[] bytes =
          view.data().asSlice(start, view.utf8End(row) - start).toArray(ValueLayout.JAVA_BYTE);
      return new BoundValue.StringValue(
          constants.encode(new String(bytes, StandardCharsets.UTF_8)));
    }
    // A nested value, or a scalar no literal holds: evaluated only.
    return null;
  }

  @Override
  public void close() {
    if (governor != null) {
      governor.close();
      governor = null;
    }
  }
}
