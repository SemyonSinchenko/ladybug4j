package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.ConstantFolder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import java.math.BigInteger;
import java.util.EnumSet;
import java.util.Optional;

/**
 * The storage column predicates of pushed conjuncts: the comparisons storage reproduces exactly,
 * evaluated as zone-map and dictionary hints, while the retained filter keeps the semantics.
 */
final class ColumnPredicateConversion {
  private ColumnPredicateConversion() {}

  /**
   * The storage column predicate of a pushed conjunct whose semantics storage reproduces exactly:
   * an {@code INT64}, {@code DATE}, timestamp, {@code FLOAT}, {@code DOUBLE}, {@code INT128} or
   * {@code DECIMAL} property compared with a constant of its type (a literal, or a cast of a
   * literal to the property's type evaluated here through the cast definitions), a {@code STRING}
   * property equal to a string literal, or a property under a widening cast compared with a
   * constant of the cast's type ({@link #castColumnPredicate}). Any other shape, and a cast whose
   * evaluation fails, is not pushed; the retained filter applies it.
   */
  static Optional<ColumnPredicate> columnPredicate(PushedPredicate pushed) {
    if (!(pushed.conjunct() instanceof ScalarFunctionExpression function)
        || function.children().size() != 2) {
      return Optional.empty();
    }
    BoundExpression left = function.children().get(0);
    BoundExpression right = function.children().get(1);
    String operator = function.overload().name().toUpperCase(java.util.Locale.ROOT);
    boolean flipped = false;
    if (!columnSide(left, pushed.property()) && columnSide(right, pushed.property())) {
      BoundExpression swap = left;
      left = right;
      right = swap;
      flipped = true;
    }
    if (!columnSide(left, pushed.property())
        || !PredicateForms.isConstantOfType(right, left.type())) {
      return Optional.empty();
    }
    boolean cast = !(left instanceof PropertyExpression);
    PropertyExpression property =
        cast ? (PropertyExpression) left.children().getFirst() : (PropertyExpression) left;
    BoundValue constant;
    try {
      constant = ConstantFolder.evaluate(right);
    } catch (BinderException e) {
      return Optional.empty();
    }
    int code =
        switch (operator) {
          case "EQUALS" -> ColumnPredicate.EQUALS;
          case "NOT_EQUALS" -> ColumnPredicate.NOT_EQUALS;
          case "GREATER_THAN" -> flipped ? ColumnPredicate.LESS_THAN : ColumnPredicate.GREATER_THAN;
          case "GREATER_THAN_EQUALS" ->
              flipped ? ColumnPredicate.LESS_THAN_EQUALS : ColumnPredicate.GREATER_THAN_EQUALS;
          case "LESS_THAN" -> flipped ? ColumnPredicate.GREATER_THAN : ColumnPredicate.LESS_THAN;
          case "LESS_THAN_EQUALS" ->
              flipped ? ColumnPredicate.GREATER_THAN_EQUALS : ColumnPredicate.LESS_THAN_EQUALS;
          default -> -1;
        };
    if (code < 0) {
      return Optional.empty();
    }
    if (cast) {
      return castColumnPredicate(code, property.type(), constant);
    }
    LogicalTypeId type = property.type().id();
    return switch (constant) {
      case BoundValue.IntegerValue value when type == LogicalTypeId.INT64 ->
          Optional.of(ColumnPredicate.compare(code, value.value()));
      case BoundValue.DoubleValue value when type == LogicalTypeId.DOUBLE ->
          Optional.of(ColumnPredicate.compareFloating(code, value.value()));
      // FLOAT statistics are stored widened to DOUBLE, and widening is exact.
      case BoundValue.FloatValue value when type == LogicalTypeId.FLOAT ->
          Optional.of(ColumnPredicate.compareFloating(code, value.value()));
      // UINT128 statistics are native placeholders, so only INT128 is pushed.
      case BoundValue.Int128Value value when type == LogicalTypeId.INT128 ->
          Optional.of(ColumnPredicate.compareWide(code, value.low(), value.high()));
      // A decimal constant of the property's own type carries the unscaled value the statistics
      // hold: one word for a decimal of at most 18 digits, two for a wider one.
      case BoundValue.DecimalValue value when value.type().equals(property.type()) ->
          Optional.of(
              property.type().physicalType() == PhysicalTypeId.INT128
                  ? ColumnPredicate.compareWide(code, value.low(), value.high())
                  : ColumnPredicate.compare(code, value.low()));
      case BoundValue.DateValue value when type == LogicalTypeId.DATE ->
          Optional.of(ColumnPredicate.compare(code, value.days()));
      case BoundValue.StringValue value
          when type == LogicalTypeId.STRING && code == ColumnPredicate.EQUALS ->
          Optional.of(ColumnPredicate.stringEquals(value.value().copyBytes()));
      // A timestamp property compared with a constant of its own type compares the stored INT64
      // values. A cast property took castColumnPredicate above.
      case BoundValue.TimestampValue value when value.type() == type ->
          Optional.of(ColumnPredicate.compare(code, value.value()));
      case BoundValue.IntegerValue _,
          BoundValue.Int128Value _,
          BoundValue.Uint128Value _,
          BoundValue.DecimalValue _,
          BoundValue.DoubleValue _,
          BoundValue.FloatValue _,
          BoundValue.DateValue _,
          BoundValue.StringValue _,
          BoundValue.TimestampValue _,
          // Native stores placeholder statistics for INTERVAL, so no zone map may read them.
          BoundValue.IntervalValue _,
          BoundValue.NullValue _,
          BoundValue.BooleanValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          Optional.empty();
    };
  }

  /**
   * Whether {@code operand} is {@code property} itself or {@code property} under a widening cast.
   */
  static boolean columnSide(BoundExpression operand, PropertyExpression property) {
    return (operand instanceof PropertyExpression found
            && found.uniqueName().equals(property.uniqueName()))
        || PredicateForms.isWideningCastOf(operand, property);
  }

  /**
   * The column predicate of {@code CAST(property) <code> constant} for a widening cast ({@link
   * PredicateForms#widens}), over the uncast property: the constant cast back to the property's
   * type, with the operator adjusted where that rounds. A decimal constant with more fraction
   * digits than the property's scale rounds up for {@code <} and {@code >=} and down for {@code <=}
   * and {@code >} ({@code x * k < u} holds exactly when {@code x < ceil(u / k)}); an equality with
   * a constant that does not cast back exactly is never true and an inequality always true, so
   * neither pushes. A constant outside the property type's range makes every comparison constant
   * for the whole type, and nothing is pushed.
   */
  static Optional<ColumnPredicate> castColumnPredicate(
      int code, LogicalType propertyType, BoundValue constant) {
    if (propertyType.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal) {
      if (!(constant instanceof BoundValue.DecimalValue value)) {
        return Optional.empty();
      }
      BigInteger unscaled = twoWords(value.low(), value.high());
      BigInteger factor = BigInteger.TEN.pow(value.scale() - decimal.scale());
      BigInteger remainder = unscaled.mod(factor);
      BigInteger floor = unscaled.subtract(remainder).divide(factor);
      BigInteger ceiling = remainder.signum() == 0 ? floor : floor.add(BigInteger.ONE);
      boolean exact = remainder.signum() == 0;
      BigInteger bound =
          switch (code) {
            case ColumnPredicate.EQUALS, ColumnPredicate.NOT_EQUALS -> exact ? floor : null;
            case ColumnPredicate.LESS_THAN, ColumnPredicate.GREATER_THAN_EQUALS -> ceiling;
            default -> floor;
          };
      BigInteger limit = BigInteger.TEN.pow(decimal.precision()).subtract(BigInteger.ONE);
      if (bound == null || bound.abs().compareTo(limit) > 0) {
        return Optional.empty();
      }
      return Optional.of(
          propertyType.physicalType() == PhysicalTypeId.INT128
              ? ColumnPredicate.compareWide(
                  code, bound.longValue(), bound.shiftRight(Long.SIZE).longValue())
              : ColumnPredicate.compare(code, bound.longValueExact()));
    }
    BigInteger value;
    if (constant instanceof BoundValue.IntegerValue integer) {
      value =
          integer.type() == LogicalTypeId.UINT64
              ? new BigInteger(Long.toUnsignedString(integer.value()))
              : BigInteger.valueOf(integer.value());
    } else if (constant instanceof BoundValue.Int128Value wide) {
      value = twoWords(wide.low(), wide.high());
    } else {
      return Optional.empty();
    }
    int bits = propertyType.physicalType().width() * Byte.SIZE;
    boolean unsigned =
        EnumSet.of(LogicalTypeId.UINT8, LogicalTypeId.UINT16, LogicalTypeId.UINT32)
            .contains(propertyType.id());
    BigInteger min = unsigned ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(bits - 1).negate();
    BigInteger max =
        (unsigned ? BigInteger.ONE.shiftLeft(bits) : BigInteger.ONE.shiftLeft(bits - 1))
            .subtract(BigInteger.ONE);
    if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
      return Optional.empty();
    }
    return Optional.of(ColumnPredicate.compare(code, value.longValueExact()));
  }

  /** The signed 128-bit integer of two two's complement words. */
  static BigInteger twoWords(long low, long high) {
    return BigInteger.valueOf(high)
        .shiftLeft(Long.SIZE)
        .add(new BigInteger(Long.toUnsignedString(low)));
  }
}
