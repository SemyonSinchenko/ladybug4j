package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArgumentAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NestedComparator;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import java.util.List;

/**
 * The worker-local structural state one function evaluator's generated kernel borrows: a {@link
 * ValueAccess} per operand, the {@link ArgumentAccess} of a variable-arity kernel, the output
 * cursor of a list-producing or element-producing kernel, and the nested comparator of a list
 * comparison or nested element search. Everything is resolved once from the complete operand and
 * result types when the evaluator is created and rebound per batch; generated classes receive it as
 * an argument and never store it.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), owned and closed by its evaluator. Not
 * thread-safe.
 */
final class StructuralContext implements AutoCloseable {

  /** The context of a kernel without structural operands. */
  static final StructuralContext NONE = new StructuralContext(null, null, null, null, null, null);

  final ValueAccess[] accesses;
  final ArgumentAccess arguments;
  final ListWriter lists;
  final ValueWriter values;
  final NestedComparator comparator;
  private final MemoryMetrics metrics;

  private StructuralContext(
      ValueAccess[] accesses,
      ArgumentAccess arguments,
      ListWriter lists,
      ValueWriter values,
      NestedComparator comparator,
      MemoryMetrics metrics) {
    this.metrics = metrics;
    this.accesses = accesses;
    this.arguments = arguments;
    this.lists = lists;
    this.values = values;
    this.comparator = comparator;
  }

  /**
   * The context of {@code function} over children of {@code childTypes}, with a result of {@code
   * resultLayout} in vectors of {@code capacity} rows; {@link #NONE} for a non-structural kernel.
   */
  static StructuralContext create(
      ExpressionDescription.Function function,
      List<LogicalType> childTypes,
      VectorLayout resultLayout,
      int capacity,
      MemoryGovernor governor) {
    if (function.kernel().capability() != VectorCapability.STRUCTURAL) {
      return NONE;
    }
    ValueAccess[] accesses = new ValueAccess[childTypes.size()];
    for (int i = 0; i < accesses.length; i++) {
      LogicalType type = childTypes.get(i);
      // An untyped NULL argument is a Boolean-layout literal, as the literal evaluator builds it.
      accesses[i] =
          new ValueAccess(
              type.id() == LogicalTypeId.ANY
                  ? VectorLayout.booleanLayout(true)
                  : NestedVectors.layoutOf(type));
    }
    ScalarImplementation implementation = function.kernel().implementation();
    ArgumentAccess arguments = implementation.isVarLength() ? new ArgumentAccess(accesses) : null;
    ListWriter lists = null;
    ValueWriter values = null;
    NestedComparator comparator = null;
    try {
      if (implementation == ScalarImplementation.LIST_EXTRACT) {
        values = new ValueWriter(resultLayout, capacity, governor);
      } else if (resultLayout.form() == VectorLayout.Form.LIST
          || resultLayout.form() == VectorLayout.Form.FIXED_LIST) {
        lists = new ListWriter(resultLayout, governor);
      }
      LogicalType compared = comparedType(implementation, childTypes);
      if (compared != null) {
        comparator = new NestedComparator(KeyShape.of(compared), governor);
      }
    } catch (RuntimeException | Error failure) {
      if (lists != null) {
        lists.close();
      }
      if (values != null) {
        values.close();
      }
      throw failure;
    }
    return new StructuralContext(
        accesses, arguments, lists, values, comparator, governor.metrics());
  }

  /**
   * The nested type a kernel compares: both operands of a list comparison, or the element of a
   * search for a nested element; {@code null} when no nested comparison runs.
   */
  private static LogicalType comparedType(
      ScalarImplementation implementation, List<LogicalType> childTypes) {
    return switch (implementation) {
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          childTypes.get(0);
      case LIST_CONTAINS, LIST_POSITION -> {
        LogicalType element = childTypes.get(1);
        boolean nested = element.id() == LogicalTypeId.LIST || element.id() == LogicalTypeId.ARRAY;
        yield nested && element.equals(CastRules.elementType(childTypes.get(0))) ? element : null;
      }
      case UNIMPLEMENTED,
          AND,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER ->
          null;
    };
  }

  /** Binds the batch's result vector to the output cursor. */
  void bindOutput(ValueVector result) {
    if (lists != null) {
      lists.bind(result);
    } else if (values != null) {
      values.bind(result);
    }
  }

  /**
   * Completes the batch's output and records the element bytes it copied as {@link
   * CopyReason#RESULT}, once per batch; a failed batch publishes nothing and records nothing.
   */
  void finishOutput() {
    long copied = 0;
    if (lists != null) {
      lists.finish();
      copied = lists.takeCopiedBytes();
    } else if (values != null) {
      values.finish();
      copied = values.takeCopiedBytes();
    }
    if (copied > 0) {
      metrics.recordCopy(CopyReason.RESULT, copied);
    }
  }

  @Override
  public void close() {
    if (lists != null) {
      lists.close();
    }
    if (values != null) {
      values.close();
    }
    if (comparator != null) {
      comparator.close();
    }
  }
}
